package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
)

const slotFile = "active-slot.txt"

// The pointer is a fixed slot identifier, never a path or command supplied by a package.
// Absence means an original installation (including first install).
func activeApp(base string) (string, error) {
	if !filepath.IsAbs(base) || !private(base, true) {
		return "", errInstallation
	}
	path := filepath.Join(base, slotFile)
	if _, err := os.Lstat(path); os.IsNotExist(err) {
		return filepath.Join(base, "app"), nil
	} else if err != nil {
		return "", err
	}
	if !private(path, false) {
		return "", errInstallation
	}
	raw, err := readLimited(path, 5)
	if err != nil {
		return "", err
	}
	name := string(raw)
	if name != "app" && name != "app-b" {
		return "", errInstallation
	}
	dir := filepath.Join(base, name)
	if !markedRuntime(dir) {
		return "", errInstallation
	}
	return dir, nil
}

func alternateApp(current string) string {
	name := "app-b"
	if filepath.Base(current) == name {
		name = "app"
	}
	return filepath.Join(filepath.Dir(current), name)
}

// Write-through replace on Windows. Never overwrite a different installation's choice.
func selectSlot(old, next string) error {
	base := filepath.Dir(old)
	if next != alternateApp(old) || !markedRuntime(next) {
		return errInstallation
	}
	file, err := os.CreateTemp(base, ".slot-")
	if err != nil {
		return err
	}
	tmp := file.Name()
	defer os.Remove(tmp)
	_, err = io.WriteString(file, filepath.Base(next))
	if err == nil {
		err = file.Sync()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return retrySharing(func() error {
		current, err := activeApp(base)
		if err != nil {
			return err
		}
		if current != old || !markedRuntime(old) || !markedRuntime(next) {
			return errInstallation
		}
		return replace(tmp, filepath.Join(base, slotFile))
	}, sharingViolation, 4*time.Second)
}

// A locked parent directory need not be deleted, renamed or modified. Only place
// a fully checked candidate in the other fixed slot. A previous inactive slot
// may be reclaimed only if a prior switch is recorded and it is ours.
func (tx *installation) switchSlot(move func(string, string) error) (failure error) {
	base := filepath.Dir(tx.app)
	other := alternateApp(tx.app)
	if !markedRuntime(tx.app) || !markedRuntime(tx.stage) {
		return errInstallation
	}
	if _, err := os.Lstat(other); !os.IsNotExist(err) {
		if err != nil {
			return phaseError("SWITCH_SLOT", err)
		}
		if !private(filepath.Join(base, slotFile), false) || !markedRuntime(other) {
			return phaseError("SWITCH_SLOT", errInstallation)
		}
		if err = move(other, tx.previous); err != nil {
			return phaseError("MOVE_OLD", err)
		}
		tx.parked = true
		defer func() {
			if failure != nil {
				if undo := move(tx.previous, other); undo != nil {
					failure = phaseError("RECOVERY", errors.Join(errRecovery, failure, undo))
				}
			}
		}()
	}
	if err := tx.placeStage(other, move); err != nil {
		return err
	}
	if err := selectSlot(tx.app, other); err != nil {
		if undo := move(other, tx.stage); undo != nil {
			return phaseError("RECOVERY", errors.Join(errRecovery, err, undo))
		}
		if tx.copied && markedRuntime(tx.stage) {
			_ = os.RemoveAll(tx.stage)
		}
		return phaseError("SWITCH_SLOT", err)
	}
	tx.oldSlot, tx.app = tx.app, other
	return nil
}

// Sometimes only the self-tested staging tree is still held by an indexer.
// Recreate it in a private sibling, compare every byte and re-check the pinned
// release. Never merge trees, follow a reparse point, or copy from the old app.
func (tx *installation) placeStage(to string, move func(string, string) error) error {
	err := move(tx.stage, to)
	if err == nil {
		return nil
	}
	if !errors.Is(err, errFilesBusy) || tx.verify == nil {
		return phaseError("SWITCH_RUNTIME", err)
	}
	if _, exists := os.Lstat(to); !os.IsNotExist(exists) {
		return phaseError("SWITCH_RUNTIME", err)
	}
	clone, err := os.MkdirTemp(filepath.Dir(tx.stage), "ns-copy-*.tmp")
	if err != nil {
		return phaseError("COPY_STAGE", err)
	}
	defer func() {
		if tx.stage != clone {
			os.RemoveAll(clone)
		}
	}()
	if err = copyStage(tx.stage, clone); err != nil {
		return phaseError("COPY_STAGE", err)
	}
	if err = tx.verify(clone); err != nil {
		return phaseError("VERIFY_STAGE", err)
	}
	if err = move(clone, to); err != nil {
		return phaseError("SWITCH_RUNTIME", err)
	}
	// NSIS will remove the original staging tree once this process returns.
	tx.stage = clone
	tx.copied = true
	return nil
}

func copyStage(src, dst string) error {
	if !markedRuntime(src) || !private(dst, true) || filepath.Dir(src) != filepath.Dir(dst) || src == dst {
		return errInstallation
	}
	var total int64
	count := 0
	return filepath.WalkDir(src, func(path string, item os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if path == src {
			return nil
		}
		count++
		rel, err := filepath.Rel(src, path)
		if err != nil || !filepath.IsLocal(rel) || !private(path, item.IsDir()) || count > 100000 {
			return errInstallation
		}
		target := filepath.Join(dst, rel)
		if item.IsDir() {
			return os.Mkdir(target, 0700)
		}
		info, err := item.Info()
		if err != nil {
			return err
		}
		total += info.Size()
		if total > 4<<30 || info.Size() > 512<<20 {
			return errInstallation
		}
		return exclusiveCopy(path, target, info)
	})
}

func exclusiveCopy(src, dst string, info os.FileInfo) error {
	if !info.Mode().IsRegular() || !private(src, false) {
		return errInstallation
	}
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	before, err := in.Stat()
	if err != nil || !os.SameFile(info, before) {
		return errInstallation
	}
	out, err := os.OpenFile(dst, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0700)
	if err != nil {
		return err
	}
	hash := sha256.New()
	n, err := io.Copy(io.MultiWriter(out, hash), io.LimitReader(in, info.Size()+1))
	if closeErr := out.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	after, err := in.Stat()
	if err != nil || n != info.Size() || after.Size() != n || !after.ModTime().Equal(info.ModTime()) || !matchesFile(dst, hex.EncodeToString(hash.Sum(nil))) {
		return errInstallation
	}
	return nil
}
