package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process-local hints only. The device must still authenticate and claim work over HTTPS. */
@RestController
class TeamDeviceSocket {
    private static final Logger log = LoggerFactory.getLogger(TeamDeviceSocket.class);
    private static final String PATH = "/device/teamops/wake";
    private static final int MAX_CONNECTIONS = 2048;
    private final ObjectProvider<TeamDevices> devices;
    private final Map<String, Channel> channels = new HashMap<>();

    TeamDeviceSocket(ObjectProvider<TeamDevices> devices) {
        this.devices = devices;
    }

    @GetMapping(PATH)
    void upgrade(HttpServletRequest request, HttpServletResponse response) throws IOException, DeploymentException {
        response.setHeader("Cache-Control", "no-store");
        if (request.getHeader("Origin") != null || request.getQueryString() != null) {
            response.setStatus(403);
            return;
        }
        if (!"GET".equals(request.getMethod()) || !"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
            response.setStatus(400);
            return;
        }
        var credentials = request.getHeaders("Authorization");
        var header = credentials.hasMoreElements() ? credentials.nextElement() : null;
        if (request.getHeader("Cookie") != null || header == null || credentials.hasMoreElements() || header.length() > 160) {
            response.setStatus(401);
            return;
        }
        String id;
        try {
            id = devices.getObject().socketId(header);
        } catch (SecurityException denied) {
            response.setStatus(401);
            return;
        }
        var channel = new Channel(id, header);
        var config = ServerEndpointConfig.Builder.create(Channel.class, PATH)
                .configurator(new ServerEndpointConfig.Configurator() {
                    @Override public <T> T getEndpointInstance(Class<T> type) {
                        return type.cast(channel);
                    }
                }).build();
        var container = (ServerContainer) request.getServletContext().getAttribute(ServerContainer.class.getName());
        container.upgradeHttpToWebSocket(request, response, config, Map.of());
    }

    void wake(String deviceId) {
        Channel channel;
        synchronized (channels) { channel = channels.get(deviceId); }
        if (channel != null) channel.signal();
    }

    void closeDevice(String deviceId) {
        Channel channel;
        synchronized (channels) { channel = channels.remove(deviceId); }
        if (channel != null) channel.close();
    }

    private final class Channel extends Endpoint {
        private final String deviceId;
        private final AtomicBoolean sending = new AtomicBoolean();
        private String handshakeCredential;
        private Session session;

        Channel(String deviceId, String handshakeCredential) {
            this.deviceId = deviceId;
            this.handshakeCredential = handshakeCredential;
        }

        @Override public void onOpen(Session session, EndpointConfig config) {
            this.session = session;
            session.setMaxIdleTimeout(90_000); // Agent sends a WebSocket ping every 30s.
            session.getAsyncRemote().setSendTimeout(5_000);
            session.setMaxTextMessageBufferSize(128);
            session.setMaxBinaryMessageBufferSize(128);
            session.addMessageHandler(String.class, (text, last) -> close());
            session.addMessageHandler(ByteBuffer.class, (data, last) -> close());
            Channel previous;
            synchronized (channels) {
                previous = channels.size() < MAX_CONNECTIONS || channels.containsKey(deviceId)
                        ? channels.put(deviceId, this) : this;
            }
            if (previous != null) previous.close();
            // A revocation could have committed between the HTTP check and registration.
            try {
                if (previous == this) return;
                devices.getObject().socketId(handshakeCredential);
                log.debug("Device wake socket established");
            } catch (SecurityException revoked) {
                close();
            } finally {
                handshakeCredential = null;
            }
        }

        void signal() {
            // Coalesce bursts. No per-device message backlog or blocking delivery on the request thread.
            if (!sending.compareAndSet(false, true)) return;
            try {
                session.getAsyncRemote().sendText("wake", result -> {
                    sending.set(false);
                    if (result.isOK()) log.debug("Device wake sent");
                    else close();
                });
            } catch (IllegalStateException disconnected) {
                close();
            }
        }

        void close() {
            synchronized (channels) { channels.remove(deviceId, this); }
            try {
                session.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, ""));
            } catch (IOException | IllegalStateException alreadyClosed) {
                // A disconnect may race revocation, reconnect or a failed send.
            }
        }

        @Override public void onClose(Session session, CloseReason reason) {
            synchronized (channels) { channels.remove(deviceId, this); }
        }

        @Override public void onError(Session session, Throwable error) {
            close();
        }
    }
}
