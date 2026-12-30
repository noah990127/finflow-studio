package main

import (
	"context"
	"runtime"
	"sync"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Win32 desktop notification area. The OS owns the banner, honors system
// notification settings, and sends clicks to a message-only hidden window.
// No PowerShell, third-party executable or system-wide registration.
var bulletinUser = windows.NewLazySystemDLL("user32.dll")
var bulletinShell = windows.NewLazySystemDLL("shell32.dll").NewProc("Shell_NotifyIconW")
var bulletinClass = windows.StringToUTF16Ptr("Databuddy.Desktop.Notifications.1")
var bulletinHandlers sync.Map
var bulletinReady sync.Once
var bulletinInstance windows.Handle

const bulletinMessage = 0x8000 + 77 // WM_APP + 77

type notificationClass struct {
	Size, Style                        uint32
	Proc                               uintptr
	ClassExtra, WindowExtra            int32
	Instance, Icon, Cursor, Background windows.Handle
	Menu, Name                         *uint16
	SmallIcon                          windows.Handle
}
type notificationData struct {
	Size                uint32
	Window              windows.Handle
	ID, Flags, Callback uint32
	Icon                windows.Handle
	Tip                 [128]uint16
	State, StateMask    uint32
	Info                [256]uint16
	Timeout             uint32
	Title               [64]uint16
	InfoFlags           uint32
	Guid                windows.GUID
	BalloonIcon         windows.Handle
}
type bulletinWinMessage struct {
	Window  windows.Handle
	Message uint32
	WP, LP  uintptr
	Time    uint32
	X, Y    int32
	Private uint32
}

func bulletinProc(hwnd windows.Handle, msg uint32, wp, lp uintptr) uintptr {
	if msg == bulletinMessage && wp == 2 {
		if lp == 0x0202 || lp == 0x0205 || lp == 0x400+5 { // WM_LBUTTONUP, WM_RBUTTONUP, NIN_BALLOONUSERCLICK
			if cb, ok := bulletinHandlers.Load(hwnd); ok {
				cb.(func())()
			}
		}
		return 0
	}
	if msg == bulletinMessage && wp == 1 {
		// Version 0 shell callback: wParam is uID and lParam is the event.
		if lp == 0x400+5 || lp == 0x0202 { // NIN_BALLOONUSERCLICK or WM_LBUTTONUP
			if cb, ok := bulletinHandlers.LoadAndDelete(hwnd); ok {
				cb.(func())()
			}
		}
		return 0
	}
	value, _, _ := bulletinUser.NewProc("DefWindowProcW").Call(uintptr(hwnd), uintptr(msg), wp, lp)
	return value
}

func openBulletinWindow(ctx context.Context) uintptr {
	bulletinReady.Do(func() {
		var module windows.Handle
		if windows.GetModuleHandleEx(2, nil, &module) != nil {
			return
		} // UNCHANGED_REFCOUNT
		c := notificationClass{Proc: windows.NewCallback(bulletinProc), Name: bulletinClass, Instance: module}
		c.Size = uint32(unsafe.Sizeof(c))
		if atom, _, _ := bulletinUser.NewProc("RegisterClassExW").Call(uintptr(unsafe.Pointer(&c))); atom != 0 {
			bulletinInstance = module
		}
	})
	if bulletinInstance == 0 || ctx.Err() != nil {
		return 0
	}
	handle, _, _ := bulletinUser.NewProc("CreateWindowExW").Call(0, uintptr(unsafe.Pointer(bulletinClass)), 0, 0, 0, 0, 0, 0,
		^uintptr(2), 0, uintptr(bulletinInstance), 0) // HWND_MESSAGE
	return handle
}

func nativeNotification(ctx context.Context, target, body string, ready chan<- bool) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	handle := openBulletinWindow(ctx)
	if handle == 0 {
		ready <- false
		return
	}
	defer bulletinUser.NewProc("DestroyWindow").Call(handle)
	icon, _, _ := bulletinUser.NewProc("LoadIconW").Call(0, 32516) // IDI_INFORMATION
	info := notificationData{Window: windows.Handle(handle), ID: 1, Flags: 1 | 2 | 4, Callback: bulletinMessage, Icon: windows.Handle(icon)}
	info.Size = uint32(unsafe.Sizeof(info))
	copy(info.Tip[:], windows.StringToUTF16(notificationTitle))
	notify := func(action uintptr) bool {
		ok, _, _ := bulletinShell.Call(action, uintptr(unsafe.Pointer(&info)))
		return ok != 0
	}
	if icon == 0 || !notify(0) {
		ready <- false
		return
	}
	defer notify(2)           // NIM_DELETE
	info.Flags = 0x10         // NIF_INFO
	info.InfoFlags = 1 | 0x80 // NIIF_INFO | NIIF_RESPECT_QUIET_TIME
	copy(info.Title[:], windows.StringToUTF16(notificationTitle))
	copy(info.Info[:], windows.StringToUTF16(body))
	if ctx.Err() != nil || !notify(1) {
		ready <- false
		return
	}
	ready <- true
	window, closeWindow := context.WithCancel(ctx)
	defer closeWindow()
	bulletinHandlers.Store(info.Window, func() {
		if window.Err() == nil {
			_ = windows.ShellExecute(0, nil, windows.StringToUTF16Ptr(target), nil, nil, windows.SW_SHOWNORMAL)
		}
		closeWindow()
	})
	defer bulletinHandlers.Delete(info.Window)
	stop := context.AfterFunc(window, func() {
		bulletinUser.NewProc("PostMessageW").Call(handle, 0, 0, 0)
	})
	defer stop()
	get, dispatch := bulletinUser.NewProc("GetMessageW"), bulletinUser.NewProc("DispatchMessageW")
	var msg bulletinWinMessage
	for window.Err() == nil {
		ok, _, _ := get.Call(uintptr(unsafe.Pointer(&msg)), handle, 0, 0)
		if int32(ok) <= 0 {
			break
		}
		dispatch.Call(uintptr(unsafe.Pointer(&msg)))
	}
}
