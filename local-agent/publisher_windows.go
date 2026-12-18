package main

import (
	"crypto/sha256"
	"crypto/x509"
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Read the actual signer selected by WinVerifyTrust. An arbitrary extra
// certificate in the PKCS#7 envelope is not proof of publisher identity.
var (
	trustDLL    = windows.NewLazySystemDLL("wintrust.dll")
	trustData   = trustDLL.NewProc("WTHelperProvDataFromStateData")
	trustSigner = trustDLL.NewProc("WTHelperGetProvSignerFromChain")
	trustCert   = trustDLL.NewProc("WTHelperGetProvCertFromChain")
)

func publisher(path string) ([32]byte, error) {
	var zero [32]byte
	name, err := windows.UTF16PtrFromString(path)
	if err != nil || trustData.Find() != nil || trustSigner.Find() != nil || trustCert.Find() != nil {
		return zero, errInstallation
	}
	info := windows.WinTrustFileInfo{Size: uint32(unsafe.Sizeof(windows.WinTrustFileInfo{})), FilePath: name}
	data := windows.WinTrustData{
		Size: uint32(unsafe.Sizeof(windows.WinTrustData{})), UIChoice: windows.WTD_UI_NONE,
		UnionChoice: windows.WTD_CHOICE_FILE, StateAction: windows.WTD_STATEACTION_VERIFY,
		FileOrCatalogOrBlobOrSgnrOrCert: unsafe.Pointer(&info),
		ProvFlags:                       windows.WTD_DISABLE_MD2_MD4 | windows.WTD_REVOCATION_CHECK_CHAIN_EXCLUDE_ROOT,
	}
	defer func() {
		data.StateAction = windows.WTD_STATEACTION_CLOSE
		windows.WinVerifyTrustEx(windows.InvalidHWND, &windows.WINTRUST_ACTION_GENERIC_VERIFY_V2, &data)
	}()
	if windows.WinVerifyTrustEx(windows.InvalidHWND, &windows.WINTRUST_ACTION_GENERIC_VERIFY_V2, &data) != nil {
		return zero, errInstallation
	}
	provider, _, _ := trustData.Call(uintptr(data.StateData))
	if provider == 0 {
		return zero, errInstallation
	}
	signer, _, _ := trustSigner.Call(provider, 0, 0, 0)
	if signer == 0 {
		return zero, errInstallation
	}
	address, _, _ := trustCert.Call(signer, 0)
	// CRYPT_PROVIDER_CERT prefix (native pointer alignment).
	type providerCert struct {
		size uint32
		cert *windows.CertContext
	}
	chain := *(**providerCert)(unsafe.Pointer(&address))
	if chain == nil || chain.size < uint32(unsafe.Sizeof(providerCert{})) || chain.cert == nil {
		return zero, errInstallation
	}
	cert := chain.cert
	if cert.EncodedCert == nil || cert.Length == 0 || cert.Length > 1<<20 {
		return zero, errInstallation
	}
	leaf, err := x509.ParseCertificate(unsafe.Slice(cert.EncodedCert, cert.Length))
	if err != nil {
		return zero, errInstallation
	}
	return sha256.Sum256(leaf.RawSubjectPublicKeyInfo), nil
}

// Fixed language/codepage in setup.nsi. This value is inside the signed PE.
func signedStamp(path string) string {
	size, err := windows.GetFileVersionInfoSize(path, nil)
	if err != nil || size == 0 || size > 1<<20 {
		return ""
	}
	buf := make([]byte, size)
	p := unsafe.Pointer(&buf[0])
	if windows.GetFileVersionInfo(path, 0, size, p) != nil {
		return ""
	}
	var value *uint16
	var n uint32
	if windows.VerQueryValue(p, "\\StringFileInfo\\040904b0\\DatabuddyUpdate", unsafe.Pointer(&value), &n) != nil ||
		value == nil || n < 2 || n > 128 {
		return ""
	}
	return windows.UTF16ToString(unsafe.Slice(value, n))
}

// Native acceptance probe. Validate the deployed console, its pinned login
// helper and the installer with the exact same trust checks as auto-update.
// It does not read the device state, start a process or accept a new version.
func checkUpdate(path string) error {
	if !releasePattern.MatchString(updateStamp) || enterpriseDigest == "" {
		return errInstallation
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	helper, err := loginSource()
	if err != nil {
		return err
	}
	key, err := publisher(exe)
	if err != nil {
		return err
	}
	for _, file := range []string{helper, path} {
		signer, err := publisher(file)
		if err != nil || signer != key {
			return errInstallation
		}
	}
	if signedStamp(path) != updateStamp {
		return errInstallation
	}
	return nil
}

// Deny replacement, deletion and modification through CreateProcess.
func holdRelease(path string) (*os.File, error) {
	name, err := windows.UTF16PtrFromString(path)
	if err != nil || !private(path, false) {
		return nil, errInstallation
	}
	h, err := windows.CreateFile(name, windows.GENERIC_READ, windows.FILE_SHARE_READ, nil, windows.OPEN_EXISTING, windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(h), path), nil
}
