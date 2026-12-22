package com.hex.hex_backend.controller;

import com.hex.hex_backend.domain.dto.JoinRoomRequest;
import com.hex.hex_backend.domain.dto.PhotoDto;
import com.hex.hex_backend.domain.dto.PhotoSubmitResponse;
import com.hex.hex_backend.domain.dto.PhotoUploadRequest;
import com.hex.hex_backend.domain.dto.PlayerDto;
import com.hex.hex_backend.domain.dto.RoomStateResponse;
import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.domain.enums.GameMode;
import com.hex.hex_backend.domain.enums.ScanDifficulty;
import com.hex.hex_backend.exception.InvalidRoomStateException;
import com.hex.hex_backend.exception.RateLimitExceededException;
import com.hex.hex_backend.exception.ResourceNotFoundException;
import com.hex.hex_backend.exception.RoomExpiredException;
import com.hex.hex_backend.exception.RoomFullException;
import com.hex.hex_backend.exception.UnauthorizedException;
import com.hex.hex_backend.repository.GridPhotoRepository;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import com.hex.hex_backend.service.RateLimiterService;
import com.hex.hex_backend.service.RoomService;
import com.hex.hex_backend.service.RoomSseService;
import com.hex.hex_backend.service.SessionTokenService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/rooms")
//@CrossOrigin(origins = "${app.frontend-url:http://localhost:5173}")
@RequiredArgsConstructor
public class RoomController {

    // 8 jugadores por sala — 9 casilleros por persona ya generan bastante
    // tráfico de SSE/fotos; sin tope, joinRoom no tenía ningún freno (a
    // diferencia de createRoom, que sí tiene rate limiter) y una sala
    // gigante rompe el layout de todas las pantallas que asumen un grupo
    // chico (waiting room, podio, contact sheet).
    private static final int MAX_PLAYERS = 8;

    private final RoomService roomService;
    private final RoomSseService sseService;
    private final RoomRepository roomRepository;
    private final PlayerRepository playerRepository;
    private final GridPhotoRepository gridPhotoRepository;
    private final SessionTokenService sessionTokenService;
    private final RateLimiterService rateLimiterService;

    /**
     * IP real del jugador. Con un proxy en el medio, request.getRemoteAddr()
     * devuelve la IP del proxy. En producción el Worker de Cloudflare manda la
     * IP del jugador en X-Client-IP; en desarrollo, el proxy de Vite la manda
     * en X-Forwarded-For (solo si tiene "xfwd: true" en su config).
     */
    private String clientKey(HttpServletRequest request) {
        String clientIp = request.getHeader("X-Client-IP");
        if (clientIp != null && !clientIp.isBlank()) {
            return clientIp.trim();
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    /**
     * Lee la cookie de sesión de la request y confirma que sea válida
     * específicamente para claimedPlayerId — así alguien que conoce el UUID
     * de otro jugador (por ejemplo viéndolo en el tráfico de red) no puede
     * marcarlo listo, subir fotos en su nombre, ni arrancar la partida
     * suplantando al host.
     */
    private void requireOwnership(HttpServletRequest request, UUID claimedPlayerId) {
        Cookie[] cookies = request.getCookies();
        String token = null;
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SessionTokenService.COOKIE_NAME.equals(c.getName())) {
                    token = c.getValue();
                    break;
                }
            }
        }
        if (!sessionTokenService.isValidFor(token, claimedPlayerId)) {
            throw new UnauthorizedException();
        }
    }

    @GetMapping("/stats")
public ResponseEntity<java.util.Map<String, Long>> getStats() {
    // Salas que todavía tienen gente jugando o esperando — no cuenta
    // COMPLETED, que igual desaparecen a la hora vía RoomCleanupService.
    long activeRooms = roomRepository.countByStatusIn(List.of(RoomStatus.WAITING, RoomStatus.ACTIVE));
    return ResponseEntity.ok(java.util.Map.of("activeRooms", activeRooms));
}

    @PostMapping
    public ResponseEntity<RoomStateResponse> createRoom(HttpServletRequest httpRequest) {
        if (!rateLimiterService.allow("create:" + clientKey(httpRequest), 10, 10 * 60 * 1000L)) {
            throw new RateLimitExceededException();
        }

        Room room = roomService.createRoom();
        return ResponseEntity.ok(RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId())));
    }

    @PostMapping("/{roomCode}/join")
    public ResponseEntity<Player> joinRoom(@PathVariable String roomCode, @RequestBody JoinRoomRequest request,
            HttpServletRequest httpRequest) {
        if (!rateLimiterService.allow("join:" + clientKey(httpRequest), 30, 10 * 60 * 1000L)) {
            throw new RateLimitExceededException();
        }

        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);

        if (room.getStatus() != RoomStatus.WAITING) {
            throw new InvalidRoomStateException();
        }

        if (playerRepository.findByRoomId(room.getId()).size() >= MAX_PLAYERS) {
            throw new RoomFullException();
        }

        String nickname = request.getNickname() == null ? "" : request.getNickname().trim();
        if (nickname.isEmpty()) {
            throw new IllegalArgumentException("El nickname no puede estar vacío.");
        }

        boolean nicknameTaken = playerRepository.findByRoomId(room.getId()).stream()
                .anyMatch(p -> p.getNickname().equalsIgnoreCase(nickname));
        if (nicknameTaken) {
            throw new IllegalArgumentException("Ese nickname ya está en uso en esta sala.");
        }

        Player player = new Player();
        player.setNickname(nickname);
        player.setRoom(room);
        player = playerRepository.save(player);

        if (room.getHostPlayerId() == null) {
            room.setHostPlayerId(player.getId());
            roomRepository.save(room);
        }

        sseService.broadcastToRoom(roomCode, "PLAYER_JOINED", PlayerDto.fromEntity(player));

        // Cookie HttpOnly, firmada específicamente para este playerId — es lo
        // único que después va a poder marcarlo listo, subir fotos en su
        // nombre, o arrancar la partida si es host. Secure porque todo el
        // proyecto corre sobre HTTPS (mkcert en dev); sin HTTPS el navegador
        // descarta la cookie en silencio.
ResponseCookie cookie = ResponseCookie.from(SessionTokenService.COOKIE_NAME, sessionTokenService.issue(player.getId()))
        .httpOnly(true)
        .secure(true)
        .sameSite("Lax")
        .path("/api")
        .maxAge(java.time.Duration.ofHours(4))
        .build();

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(player);
    }

    // Safari/WebKit bufferea agresivamente el body de una respuesta SSE si no
    // ve estos headers explícitos (Cache-Control/Connection para el propio
    // WebKit, X-Accel-Buffering para cuando hay un proxy tipo nginx en el
    // medio) — sin esto el EventSource nunca termina de "abrir" del lado del
    // cliente aunque el backend ya haya registrado todo bien.
    private ResponseEntity<SseEmitter> sseResponse(SseEmitter emitter) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header(HttpHeaders.CONNECTION, "keep-alive")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    @GetMapping(path = "/{roomCode}/stream/{playerId}", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamUpdates(@PathVariable String roomCode, @PathVariable UUID playerId,
            HttpServletRequest httpRequest) {
        // OJO: este método produce text/event-stream, y EventSource manda
        // Accept: text/event-stream puro (sin comodín ningún tipo JSON). Si
        // dejamos que una excepción se propague hasta el GlobalExceptionHandler
        // normal, Spring intenta negociar un body JSON contra un Accept que
        // solo permite event-stream, no encuentra conversor compatible, y el
        // resultado es un 500 con el body vacío en vez del 401/404 que
        // corresponde — el cliente nunca se entera de qué pasó en realidad.
        // Por eso acá abajo capturamos todo lo que antes tiraba
        // orElseThrow/requireOwnership y lo mandamos como un evento SSE de
        // error real, dentro del mismo content-type que el cliente pidió.
        RoomService.ReconnectResult reconnectResult;
        try {
            requireOwnership(httpRequest, playerId);

            roomRepository.findByRoomCode(roomCode)
                    .orElseThrow(ResourceNotFoundException::new);

            Player player = playerRepository.findById(playerId)
                    .orElseThrow(ResourceNotFoundException::new);

            if (!roomCode.equals(player.getRoom().getRoomCode())) {
                throw new ResourceNotFoundException();
            }

            // handleReconnect tira RoomExpiredException si la sala pasó su
            // TTL — tiene que quedar dentro de este
            // mismo try para caer en subscribeWithImmediateError() en vez
            // de reventar como 500 (ver comentario de arriba).
            reconnectResult = roomService.handleReconnect(roomCode, playerId);
        } catch (UnauthorizedException | ResourceNotFoundException | RoomExpiredException ex) {
            return sseResponse(sseService.subscribeWithImmediateError(ex));
        }

        // Si el jugador estaba marcado como desconectado (se cortó a mitad de
        // partida), avisamos al resto de la sala apenas vuelve — su propio
        // snapshot inicial ya se lo manda subscribe() más abajo.
        if (reconnectResult.wasReconnect()) {
            sseService.broadcastToRoom(roomCode, "GAME_STATE", reconnectResult.state());
        }

        return sseResponse(sseService.subscribe(roomCode, playerId, reconnectResult.state(), () -> {
            RoomStateResponse updated = roomService.handleDisconnect(roomCode, playerId);
            if (updated != null) {
                sseService.broadcastToRoom(roomCode, "GAME_STATE", updated);
            }
        }));
    }

    /**
     * Modo espectador: alguien entra a ver una sala sin jugar (útil para
     * gente que se sumó tarde y ya está ACTIVE, o para mirar el podio de
     * afuera). No hay Player ni cookie de sesión detrás — el UUID generado
     * acá es solo la clave para el mapa de emitters de RoomSseService, se
     * descarta apenas se cierra la conexión. Por eso mismo no necesita
     * requireOwnership: no hay ninguna acción de escritura que proteger.
     */
@GetMapping(path = "/{roomCode}/spectate", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
public ResponseEntity<SseEmitter> spectate(@PathVariable String roomCode, HttpServletRequest httpRequest) {
    try {
        if (!rateLimiterService.allow("spectate:" + clientKey(httpRequest), 20, 10 * 60 * 1000L)) {
            throw new RateLimitExceededException();
        }

        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);

        RoomStateResponse snapshot = RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));

        return sseResponse(sseService.subscribe(roomCode, UUID.randomUUID(), snapshot, () -> {}));
    } catch (ResourceNotFoundException | RateLimitExceededException ex) {
        return sseResponse(sseService.subscribeWithImmediateError(ex));
    }
}

    @PostMapping("/{roomCode}/start")
    public ResponseEntity<RoomStateResponse> startGame(@PathVariable String roomCode,
            @RequestParam UUID playerId,
            @RequestParam(required = false) Integer timeLimitMinutes,
            // Los ajustes de AJUSTES.EXE viajan acá y no en el create:
            // el Host los puede tocar hasta el momento de arrancar. Todos
            // opcionales — un cliente viejo que no los manda deja los que ya
            // tenga la sala (ver RoomService.startGame).
            @RequestParam(required = false) ScanDifficulty difficulty,
            @RequestParam(required = false) Boolean keepBestPhoto,
            @RequestParam(required = false) GameMode gameMode,
            HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, playerId);

        Room room = roomService.startGame(roomCode, playerId, timeLimitMinutes, difficulty, keepBestPhoto, gameMode);
        RoomStateResponse response = RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));

        sseService.broadcastToRoom(roomCode, "GAME_STARTED", response);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{roomCode}/restart")
    public ResponseEntity<RoomStateResponse> restartRoom(@PathVariable String roomCode,
            @RequestParam UUID playerId, HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, playerId);

        Room room = roomService.restartRoom(roomCode, playerId);
        RoomStateResponse response = RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));

        // GAME_STATE (no un evento nuevo): el frontend ya sabe reaccionar a
        // este evento y a un status WAITING — reusarlo evita tener que
        // enseñarle un tipo de evento más a useSSE para esto.
        sseService.broadcastToRoom(roomCode, "GAME_STATE", response);
        return ResponseEntity.ok(response);
    }

    @PatchMapping("/{roomCode}/players/{playerId}/ready")
    public ResponseEntity<RoomStateResponse> setReady(@PathVariable String roomCode,
            @PathVariable UUID playerId, @RequestBody com.hex.hex_backend.domain.dto.ReadyRequest request,
            HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, playerId);

        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);
        Player player = playerRepository.findById(playerId)
                .orElseThrow(ResourceNotFoundException::new);

        player.setReady(request.isReady());
        playerRepository.save(player);

        RoomStateResponse response = RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));

        sseService.broadcastToRoom(roomCode, "GAME_STATE", response);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{roomCode}/photos")
public ResponseEntity<PhotoSubmitResponse> submitPhoto(@PathVariable String roomCode,
            @RequestBody PhotoUploadRequest request, HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, request.getPlayerId());

        if (!rateLimiterService.allow("photo:" + request.getPlayerId(), 30, 60 * 1000L)) {
            throw new RateLimitExceededException();
        }

        RoomService.PhotoSubmission submission = roomService.submitPhoto(
                roomCode,
                request.getPlayerId(),
                request.getSlotIndex(),
                request.getImageBase64());

        // Una toma rechazada por conservar-la-mejor (ver RoomService) no
        // cambió nada del estado de la sala: no se subió imagen nueva, el
        // casillero sigue con la foto de antes y el score total del jugador
        // es el mismo. Broadcastear igual sería mandarle a los otros ocho un
        // PHOTO_UPLOADED que no actualiza nada. Solo se avisa si entró.
        if (submission.accepted()) {
            sseService.broadcastToRoom(roomCode, "PHOTO_UPLOADED", PhotoDto.fromEntity(submission.photo()));

            // Si esa foto hizo que la sala se completara (ej. único jugador termina su última casilla),
            // avisamos el nuevo estado para que el frontend redirija solo al podio.
            Room room = roomRepository.findByRoomCode(roomCode).orElseThrow(ResourceNotFoundException::new);
            if (room.getStatus() == RoomStatus.COMPLETED) {
                RoomStateResponse response = RoomStateResponse.fromEntity(
                        room,
                        playerRepository.findByRoomId(room.getId()),
                        gridPhotoRepository.findByRoomId(room.getId()));
                sseService.broadcastToRoom(roomCode, "GAME_STATE", response);
            }
        }

        return ResponseEntity.ok(PhotoSubmitResponse.fromSubmission(submission));
    }

    /**
     * El jugador sale por su cuenta. Sin esto el backend solo ve un stream que
     * se corta, y le guardaría el lugar durante el margen de reconexión.
     * Idempotente: si ya no estaba, responde 204 igual.
     */
    @PostMapping("/{roomCode}/leave")
    public ResponseEntity<Void> leaveRoom(@PathVariable String roomCode,
            @RequestParam UUID playerId, HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, playerId);

        sseService.close(roomCode, playerId);
        RoomStateResponse updated = roomService.leaveRoom(roomCode, playerId);
        if (updated != null) {
            sseService.broadcastToRoom(roomCode, "GAME_STATE", updated);
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * El Host echa a un jugador de la waiting room. La cookie tiene que ser
     * la del Host (requesterId), no la del jugador que se va — es la
     * diferencia con el resto de los endpoints, donde quien hace la acción es
     * el dueño del playerId de la URL.
     */
    @DeleteMapping("/{roomCode}/players/{playerId}")
    public ResponseEntity<RoomStateResponse> kickPlayer(@PathVariable String roomCode,
            @PathVariable UUID playerId,
            @RequestParam UUID requesterId,
            HttpServletRequest httpRequest) {
        requireOwnership(httpRequest, requesterId);

        RoomStateResponse response = roomService.kickPlayer(roomCode, playerId, requesterId);

        // Primero al que echamos (por su stream, que además se cierra), y
        // después al resto: si fuera al revés, el broadcast general le
        // llegaría también al expulsado —todavía suscripto— y su UI
        // procesaría un GAME_STATE de una sala en la que ya no está.
        sseService.sendToPlayerAndClose(roomCode, playerId, "KICKED", Map.of("roomCode", roomCode));
        sseService.broadcastToRoom(roomCode, "GAME_STATE", response);

        return ResponseEntity.ok(response);
    }
}