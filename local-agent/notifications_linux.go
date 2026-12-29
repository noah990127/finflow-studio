package main

import (
	"context"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"time"

	"github.com/godbus/dbus/v5"
)

const notifyService = "org.freedesktop.Notifications"
const notifyObject = dbus.ObjectPath("/org/freedesktop/Notifications")

func nativeNotification(ctx context.Context, target, body string, ready chan<- bool) {
	// Never autolaunch a session bus or connect to a remote address.
	address := os.Getenv("DBUS_SESSION_BUS_ADDRESS")
	if address == "" {
		address = "unix:path=/run/user/" + strconv.Itoa(os.Geteuid()) + "/bus"
	}
	if !strings.HasPrefix(address, "unix:") || strings.Contains(address, ";") {
		ready <- false
		return
	}
	conn, err := dbus.Connect(address, dbus.WithContext(ctx))
	if err != nil {
		ready <- false
		return
	}
	defer conn.Close()
	signals := make(chan *dbus.Signal, 4)
	conn.Signal(signals)
	defer conn.RemoveSignal(signals)
	clicked := conn.AddMatchSignalContext(ctx, dbus.WithMatchSender(notifyService),
		dbus.WithMatchInterface(notifyService), dbus.WithMatchObjectPath(notifyObject)) == nil
	actions := []string{}
	if clicked {
		actions = []string{"default", "打开工作台"}
	}
	var id uint32
	err = conn.Object(notifyService, notifyObject).CallWithContext(ctx, notifyService+".Notify", 0,
		notificationTitle, uint32(0), "dialog-information", notificationTitle, body, actions, map[string]dbus.Variant{}, int32(-1)).Store(&id)
	ready <- err == nil && id != 0
	if err != nil || id == 0 || !clicked {
		return
	}
	var owner string
	if conn.BusObject().CallWithContext(ctx, "org.freedesktop.DBus.GetNameOwner", 0, notifyService).Store(&owner) != nil {
		return
	}
	for {
		select {
		case <-ctx.Done():
			return
		case s, ok := <-signals:
			if !ok {
				return
			}
			if s == nil || s.Sender != owner || s.Path != notifyObject || len(s.Body) != 2 || s.Body[0] != id {
				continue
			}
			if s.Name == notifyService+".NotificationClosed" {
				return
			}
			if s.Name == notifyService+".ActionInvoked" && s.Body[1] == "default" && ctx.Err() == nil {
				open, cancel := context.WithTimeout(ctx, 10*time.Second)
				defer cancel()
				_ = exec.CommandContext(open, "/usr/bin/xdg-open", target).Run()
				return
			}
		}
	}
}
