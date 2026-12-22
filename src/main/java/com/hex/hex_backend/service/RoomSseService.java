package com.hex.hex_backend.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class RoomSseService {

    // Estructura: Map<RoomCode, Map<PlayerId, SseEmitter>>
    private final Map<String, Map<UUID, SseEmitter>> roomEmitters = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String roomCode, UUID playerId, Object initialSnapshot, Runnable onDisconnect) {
        // Timeout largo (ej. 30 minutos) ya que la partida dura poco.
        SseEmitter emitter = new SseEmitter(1800000L);
        
        // Limpieza estricta para evitar Memory Leaks si el usuario cierra la
        // pestaña de golpe. Solo cuenta como desconexión si este emitter seguía
        // siendo el vigente: al volver de segundo plano el cliente abre un
        // stream nuevo, y el viejo recién muere (y avisa) varios segundos
        // después. Sin ese chequeo, el viejo daba de baja al nuevo.
        Runnable onClosed = () -> {
            if (removeEmitter(roomCode, playerId, emitter)) {
                onDisconnect.run();
            }
        };
        emitter.onCompletion(onClosed);
        emitter.onTimeout(onClosed);
        emitter.onError(e -> onClosed.run());

        SseEmitter previous = register(roomCode, playerId, emitter);
        if (previous != null) {
            // Ya no es el vigente, así que cerrarlo no dispara onDisconnect.
            previous.complete();
        }

        try {
            // Bug conocido de Safari/iOS: WebKit bufferea agresivamente la
            // respuesta y no "abre" el EventSource del lado del cliente hasta
            // que llega contenido — sin este evento chico primero, el join
            // se registra bien en el backend pero la UI se queda pegada en
            // el Lobby esperando un GAME_STATE que WebKit todavía no entregó.
            emitter.send(SseEmitter.event().name("init").data("connected"));
            // SNAPSHOT INICIAL: Mandamos el estado actual al conectarse (Soporta F5/Refrescos)
            emitter.send(SseEmitter.event().name("GAME_STATE").data(initialSnapshot));
        } catch (IOException e) {
            removeEmitter(roomCode, playerId, emitter);
        }

        return emitter;
    }

    public boolean isConnected(String roomCode, UUID playerId) {
        Map<UUID, SseEmitter> emitters = roomEmitters.get(roomCode);
        return emitters != null && emitters.containsKey(playerId);
    }

    /** Cierra el stream de un jugador que se va por su cuenta, sin avisar desconexión. */
    public void close(String roomCode, UUID playerId) {
        Map<UUID, SseEmitter> emitters = roomEmitters.get(roomCode);
        SseEmitter emitter = emitters == null ? null : emitters.get(playerId);
        if (emitter != null && removeEmitter(roomCode, playerId, emitter)) {
            emitter.complete();
        }
    }

    // Para cuando la sesión/sala/jugador no son válidos: en vez de dejar que
    // el controller tire una excepción normal (que Spring no puede resolver
    // en JSON contra un cliente que solo acepta text/event-stream — termina
    // en 500 con body vacío), mandamos un emitter que abre, manda un evento
    // "FATAL_ERROR" con el motivo, y se cierra. El cliente lo recibe como un
    // evento SSE real y puede reaccionar al toque, sin esperar 5 reintentos
    // de red contra un endpoint que siempre va a fallar igual.
    public SseEmitter subscribeWithImmediateError(RuntimeException reason) {
        SseEmitter emitter = new SseEmitter(5000L);
        try {
            emitter.send(SseEmitter.event().name("FATAL_ERROR").data(Map.of(
                    "error", reason.getClass().getSimpleName(),
                    "message", reason.getMessage() != null ? reason.getMessage() : "")));
            emitter.complete();
        } catch (IOException e) {
            emitter.completeWithError(e);
        }
        return emitter;
    }

    /**
     * Manda un evento a UN jugador puntual y le cierra el stream. Es lo que
     * necesita el kick del Host: el resto de la sala se entera por el
     * GAME_STATE de siempre, pero al que echaron hay que avisarle a él solo,
     * porque el evento es sobre él (y porque su sesión deja de ser válida en
     * el mismo instante).
     *
     * Cerrar el emitter acá es a propósito: sin eso, el cliente se queda con
     * un EventSource abierto contra una sala en la que su Player ya no
     * existe, y recién se entera al próximo reintento — que además le llega
     * como FATAL_ERROR genérico ("la sala ya no existe"), que no es lo que
     * pasó.
     */
    public void sendToPlayerAndClose(String roomCode, UUID playerId, String eventName, Object data) {
        Map<UUID, SseEmitter> emitters = roomEmitters.get(roomCode);
        if (emitters == null) return;

        SseEmitter emitter = emitters.get(playerId);
        if (emitter == null) return;

        // Antes de cerrarlo, para que el cierre no cuente como desconexión.
        removeEmitter(roomCode, playerId, emitter);
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
            emitter.complete();
        } catch (IOException | IllegalStateException e) {
            // Ya no estaba del otro lado.
            emitter.completeWithError(e);
        }
    }

    public void broadcastToRoom(String roomCode, String eventName, Object data) {
        Map<UUID, SseEmitter> emitters = roomEmitters.get(roomCode);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        emitters.forEach((playerId, emitter) -> {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data));
            } catch (IOException | IllegalStateException e) {
                // Si falla el envío (ej. perdió señal WiFi) lo cerramos, y no
                // lo sacamos del mapa acá: de eso se encarga su callback, que
                // además tiene que avisar la desconexión.
                emitter.completeWithError(e);
            }
        });
    }

    // Los proxies (Cloudflare incluido) cortan una conexión que pasa mucho rato
    // sin datos, y un lobby quieto no emite nada. Un comentario SSE mantiene el
    // stream vivo sin disparar ningún evento en el cliente.
    @Scheduled(fixedRate = 20000)
    public void heartbeat() {
        roomEmitters.forEach((roomCode, emitters) -> emitters.forEach((playerId, emitter) -> {
            try {
                emitter.send(SseEmitter.event().comment("ping"));
            } catch (IOException | IllegalStateException e) {
                emitter.completeWithError(e);
            }
        }));
    }

    // Alta y baja van por compute() para que sean atómicas por sala: si no, un
    // alta podía caer en un mapa interno que otra baja estaba descartando por
    // vacío, y ese stream no recibía ningún evento más.
    private SseEmitter register(String roomCode, UUID playerId, SseEmitter emitter) {
        AtomicReference<SseEmitter> previous = new AtomicReference<>();
        roomEmitters.compute(roomCode, (code, emitters) -> {
            Map<UUID, SseEmitter> target = emitters == null ? new ConcurrentHashMap<>() : emitters;
            previous.set(target.put(playerId, emitter));
            return target;
        });
        return previous.get();
    }

    /** Devuelve false si ese emitter ya no era el vigente del jugador. */
    private boolean removeEmitter(String roomCode, UUID playerId, SseEmitter emitter) {
        AtomicBoolean removed = new AtomicBoolean(false);
        roomEmitters.computeIfPresent(roomCode, (code, emitters) -> {
            removed.set(emitters.remove(playerId, emitter));
            return emitters.isEmpty() ? null : emitters;
        });
        return removed.get();
    }
}