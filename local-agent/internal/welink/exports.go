package welink

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

type export struct {
	meeting
	transcript
}

// Look up IDs by scanning a dedicated, bounded directory. No wire value is
// ever passed to the filesystem, even after validation of the meeting ID.
func (c *Connector) readExports(ctx context.Context, req request) (json.RawMessage, error) {
	root, err := os.OpenRoot(c.cfg.ExportDir)
	if err != nil {
		return nil, failed
	}
	defer root.Close()
	dir, err := root.Open(".")
	if err != nil {
		return nil, failed
	}
	defer dir.Close()
	info, err := dir.Stat()
	if err != nil || !os.SameFile(c.exportInfo, info) || writableByOthers(info) {
		return nil, failed
	}
	const maxEntries = 512
	files, err := dir.ReadDir(maxEntries + 1)
	if err != nil && err != io.EOF {
		return nil, failed
	}
	if len(files) > maxEntries {
		return nil, invalid
	}

	remaining := 16 << 20
	seen := map[string]bool{}
	list := listing{Meetings: []meeting{}}
	var match transcript
	for _, file := range files {
		if ctx.Err() != nil {
			return nil, timedOut
		}
		name := file.Name()
		ext := strings.ToLower(filepath.Ext(name))
		if strings.HasPrefix(name, ".") || (ext != ".json" && ext != ".txt") || !file.Type().IsRegular() {
			continue
		}
		raw, err := readFile(root, name)
		if err != nil {
			return nil, err
		}
		remaining -= len(raw)
		if remaining < 0 {
			return nil, invalid
		}
		doc, ok := parseExport(name, ext, raw)
		if !ok || seen[doc.ID] {
			return nil, invalid
		}
		seen[doc.ID] = true
		if req.Op == "IMPORT" && req.MeetingID == doc.ID {
			match = doc.transcript
		}
		if req.Op == "LIST" && strings.HasPrefix(doc.HeldAt, req.Date+"T") {
			list.Meetings = append(list.Meetings, doc.meeting)
			if len(list.Meetings) > 100 {
				return nil, invalid
			}
		}
	}
	if req.Op == "IMPORT" {
		if match.Text == "" {
			return nil, notFound
		}
		return json.Marshal(match)
	}
	slices.SortFunc(list.Meetings, func(a, b meeting) int {
		at, _ := time.Parse(time.RFC3339, a.HeldAt)
		bt, _ := time.Parse(time.RFC3339, b.HeldAt)
		if at.Equal(bt) {
			return strings.Compare(a.ID, b.ID)
		}
		return at.Compare(bt)
	})
	return json.Marshal(list)
}

func readFile(root *os.Root, name string) ([]byte, error) {
	info, err := root.Lstat(name)
	if err != nil || !info.Mode().IsRegular() || info.Size() > maxJSON {
		return nil, invalid
	}
	f, err := root.OpenFile(name, exportFlags, 0)
	if err != nil {
		return nil, failed
	}
	defer f.Close()
	actual, err := f.Stat()
	if err != nil || !os.SameFile(info, actual) || !actual.Mode().IsRegular() || !personalExport(f, actual) {
		return nil, failed
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxJSON+1))
	if err != nil || len(raw) > maxJSON {
		return nil, invalid
	}
	return raw, nil
}

func parseExport(name, ext string, raw []byte) (export, bool) {
	var doc export
	raw = bytes.TrimPrefix(raw, []byte("\xef\xbb\xbf"))
	if ext == ".json" {
		if !decode(raw, &doc) {
			return doc, false
		}
	} else {
		const layout = "2006-01-02_1504"
		base := strings.TrimSuffix(name, filepath.Ext(name))
		if len(base) <= len(layout)+1 || base[len(layout)] != '_' {
			return doc, false
		}
		when, err := time.ParseInLocation(layout, base[:len(layout)], time.Local)
		if err != nil || when.Format(layout) != base[:len(layout)] {
			return doc, false
		}
		// The content participates in the ID so a later replacement of the
		// same TXT export cannot silently change a pending selection.
		sum := sha256.Sum256(append([]byte(name+"\x00"), raw...))
		doc.ID = fmt.Sprintf("txt-%x", sum[:16])
		doc.Title = base[len(layout)+1:]
		doc.HeldAt = when.Format(time.RFC3339)
		doc.Text = string(raw)
	}
	return doc, doc.valid() && validText(doc.Text, 60000)
}
