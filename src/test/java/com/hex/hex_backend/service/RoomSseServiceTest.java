package com.hex.hex_backend.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RoomSseServiceTest {

    private static final String ROOM = "AB12C";

    private final RoomSseService service = new RoomSseService();
    private final UUID playerId = UUID.randomUUID();

    /** Dispara lo que dispararía el contenedor al terminar la conexión. */
    private static void containerCompletes(SseEmitter emitter) {
        Runnable callback = (Runnable) ReflectionTestUtils.getField(emitter, "completionCallback");
        callback.run();
    }

    @Test
    @DisplayName("un stream viejo que muere tarde no da de baja al nuevo")
    void staleEmitterDoesNotDisconnectTheNewOne() {
        AtomicInteger disconnects = new AtomicInteger();
        SseEmitter old = service.subscribe(ROOM, playerId, "s", disconnects::incrementAndGet);
        SseEmitter current = service.subscribe(ROOM, playerId, "s", disconnects::incrementAndGet);

        containerCompletes(old);

        assertThat(disconnects).hasValue(0);
        assertThat(service.isConnected(ROOM, playerId)).isTrue();

        containerCompletes(current);

        assertThat(disconnects).hasValue(1);
        assertThat(service.isConnected(ROOM, playerId)).isFalse();
    }

    @Test
    @DisplayName("un corte avisa una sola vez aunque lleguen varios callbacks")
    void notifiesDisconnectOnce() {
        AtomicInteger disconnects = new AtomicInteger();
        SseEmitter emitter = service.subscribe(ROOM, playerId, "s", disconnects::incrementAndGet);

        containerCompletes(emitter);
        containerCompletes(emitter);

        assertThat(disconnects).hasValue(1);
    }

    @Test
    @DisplayName("salir por cuenta propia no cuenta como desconexión")
    void closeDoesNotNotify() {
        AtomicInteger disconnects = new AtomicInteger();
        SseEmitter emitter = service.subscribe(ROOM, playerId, "s", disconnects::incrementAndGet);

        service.close(ROOM, playerId);
        containerCompletes(emitter);

        assertThat(disconnects).hasValue(0);
        assertThat(service.isConnected(ROOM, playerId)).isFalse();
    }
}
