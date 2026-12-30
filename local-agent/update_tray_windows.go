package main

import (
	"context"
	"runtime"
	"sync/atomic"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Run inside the existing login process. A separate monitor launched from
// Desktop/app would keep the old installation directory open during handoff.
// Never take a device lock, display meeting content or require notification grants.
func updateTray(ctx context.Context, events <-chan updateSnapshot, api *API) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	handle := openBulletinWindow(ctx)
	if handle == 0 {
		return
	}
	defer bulletinUser.NewProc("DestroyWindow").Call(handle)
	icon, _, _ := bulletinUser.NewProc("LoadIconW").Call(0, 32516)
	if icon == 0 {
		return
	}
	info := notificationData{Window: windows.Handle(handle), ID: 2, Callback: bulletinMessage, Icon: windows.Handle(icon)}
	info.Size = uint32(unsafe.Sizeof(info))
	notify := func(action uintptr) bool {
		ok, _, _ := bulletinShell.Call(action, uintptr(unsafe.Pointer(&info)))
		return ok != 0
	}
	defer notify(2) // NIM_DELETE
	var latest updateSnapshot
	var offers trayOffers
	// Keep the final UTF-16 code unit clear even for long version labels.
	text := func(dst []uint16, value string) {
		clear(dst)
		copy(dst[:len(dst)-1], windows.StringToUTF16(value))
	}
	refresh := func() {
		text(info.Tip[:], "Databuddy · "+latest.text(time.Now()))
		info.Flags = 1 | 2 | 4 // NIF_MESSAGE | NIF_ICON | NIF_TIP
		if !notify(1) {
			notify(0)
		} // First sample, or Explorer restarted.
	}
	const redraw = 0x8000 + 78
	const feedback = redraw + 1
	ctx, cancel := context.WithCancel(ctx)
	// Relay only the most recent state, without passing Go pointers
	// through Windows messages. All shell callbacks run on the UI thread.
	var display atomic.Pointer[updateSnapshot]
	post := bulletinUser.NewProc("PostMessageW")
	banner := func(body string) bool {
		info.Flags = 0x10         // NIF_INFO
		info.InfoFlags = 1 | 0x80 // NIIF_INFO | NIIF_RESPECT_QUIET_TIME
		text(info.Title[:], "Databuddy 桌面助手")
		text(info.Info[:], body)
		return notify(1)
	}
	var prompting atomic.Bool
	result := make(chan string, 1)
	bulletinHandlers.Store(info.Window, func() {
		refresh()
		if offer := latest.installOffer(); offer != "" {
			if !prompting.CompareAndSwap(false, true) {
				return
			}
			// Neither the modal dialog nor the network round-trip may block
			// status updates, teardown, or a concurrent web confirmation.
			go func() {
				question := windows.StringToUTF16Ptr("现在更新这台电脑的桌面助手吗？\n\n" + installWarning + "\n\n选择“否”可继续工作，稍后再更新。")
				title := windows.StringToUTF16Ptr("Databuddy 桌面助手更新")
				answer, err := windows.MessageBox(0, question, title, windows.MB_YESNO|windows.MB_DEFBUTTON2|windows.MB_ICONQUESTION|windows.MB_SETFOREGROUND)
				if err != nil || answer != 6 || ctx.Err() != nil { // IDYES
					prompting.Store(false)
					return
				}
				if current := display.Load(); current == nil || current.installOffer() != offer || api.confirmInstall(ctx, offer) != nil {
					offer = ""
				}
				if ctx.Err() == nil {
					result <- offer
					post.Call(handle, feedback, 0, 0)
				}
			}()
			return
		}
		body := latest.text(time.Now())
		if v := latest.Update; v != nil && !v.UpdatedAt.IsZero() && versionLabel.MatchString(v.UpdatedVersion) {
			body += "\n上次更新成功 · " + v.UpdatedVersion + " · " + v.UpdatedAt.Local().Format("01-02 15:04")
		}
		banner(body)
	})
	defer bulletinHandlers.Delete(info.Window)
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				post.Call(handle, 0, 0, 0)
				return
			case <-ticker.C:
			case next := <-events:
				display.Store(&next)
			}
			post.Call(handle, redraw, 0, 0)
		}
	}()
	defer func() { cancel(); <-stopped }()
	get, dispatch := bulletinUser.NewProc("GetMessageW"), bulletinUser.NewProc("DispatchMessageW")
	var msg bulletinWinMessage
	for ctx.Err() == nil {
		ok, _, _ := get.Call(uintptr(unsafe.Pointer(&msg)), handle, 0, 0)
		if int32(ok) <= 0 {
			break
		}
		if msg.Message == redraw {
			if sample := display.Load(); sample != nil {
				latest = offers.current(*sample, time.Now())
			}
			refresh()
			offers.remind(latest, banner)
		} else if msg.Message == feedback {
			select {
			case offer := <-result:
				prompting.Store(false)
				if offer != "" {
					offers.pending = offer
					offers.until = time.Now().Add(90 * time.Second)
					latest = offers.current(latest, time.Now())
					refresh()
					banner("已确认本次更新，可在助手图标或工作台查看进度。")
				} else {
					banner("未收到本次更新的确认回执，请在工作台核对最新状态。")
				}
			default:
			}
		} else {
			dispatch.Call(uintptr(unsafe.Pointer(&msg)))
		}
	}
}
