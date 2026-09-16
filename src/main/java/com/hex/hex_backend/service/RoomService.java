package com.hex.hex_backend.service;

import com.hex.hex_backend.domain.dto.RoomStateResponse;
import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.hex.hex_backend.domain.entity.GridPhoto;
import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.domain.enums.ScanDifficulty;
import com.hex.hex_backend.exception.InvalidRoomStateException;
import com.hex.hex_backend.exception.PhotoUploadFailedException;
import com.hex.hex_backend.exception.ResourceNotFoundException;
import com.hex.hex_backend.exception.RoomAlreadyStartedException;
import com.hex.hex_backend.exception.RoomCollisionException;
import com.hex.hex_backend.exception.RoomExpiredException;
import com.hex.hex_backend.repository.GridPhotoRepository;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomService {

    private final RoomRepository roomRepository;
    private final PlayerRepository playerRepository;
    private final GridPhotoRepository gridPhotoRepository;
    private final PinGeneratorService pinGenerator;
    private final ColorMathService colorMath;
    private final Cloudinary cloudinary;
    private final RoomSseService sseService;
    // Fronteras de transacción explícitas para submitPhoto — ver el bloque de
    // comentarios de ese método: las fases son privadas de esta clase y una
    // llamada interna no pasa por el proxy, así que @Transactional ahí sería
    // letra muerta.
    private final TransactionTemplate txTemplate;

    @Transactional
    public Room createRoom() {
        int maxRetries = 3;
        for (int i = 0; i < maxRetries; i++) {
            try {
                Room room = new Room();
                room.setRoomCode(pinGenerator.generatePin());
                room.setStatus(RoomStatus.WAITING);
                return roomRepository.save(room);
            } catch (DataIntegrityViolationException e) {
                if (i == maxRetries - 1) {
                    throw new RoomCollisionException();
                }
            }
        }
        throw new RoomCollisionException();
    }

    // Mismos límites que HostSettingsModal.tsx en el frontend
    // (DEFAULT/MAX_TIME_LIMIT_MINUTES) — si se tocan acá, hay que tocarlos ahí
    // también. null (cliente viejo, o llamada directa a la API sin el param)
    // cae al default; cualquier otra cosa se acota al rango [1, MAX] en vez
    // de confiar ciegamente en lo que mande el cliente.
    private static final int DEFAULT_TIME_LIMIT_MINUTES = 5;
    private static final int MAX_TIME_LIMIT_MINUTES = 45;

    private int resolveTimeLimitMinutes(Integer requested) {
        if (requested == null) return DEFAULT_TIME_LIMIT_MINUTES;
        return Math.max(1, Math.min(MAX_TIME_LIMIT_MINUTES, requested));
    }

@Transactional
    public Room startGame(String roomCode, UUID requestingPlayerId, Integer timeLimitMinutes,
            ScanDifficulty difficulty, Boolean keepBestPhoto) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);
        
        if (room.getStatus() != RoomStatus.WAITING) {
            throw new InvalidRoomStateException();
        }

        if (!requestingPlayerId.equals(room.getHostPlayerId())) {
            throw new IllegalStateException("Solo el dueño de la sala puede iniciar la partida.");
        }

        java.util.List<Player> players = playerRepository.findByRoomId(room.getId());
        // El Host no tiene botón de "listo" en el frontend (ver WaitingRoom
        // en App.tsx: solo los invitados marcan ready) — exigirle isReady()
        // acá también dejaba al Host solo en la sala con un IllegalStateException
        // sin manejador dedicado en GlobalExceptionHandler (cae al catch-all
        // de Exception -> 500) cada vez que intentaba arrancar en modo solo,
        // porque su propio Player.ready nunca pasa a true. Solo los
        // invitados (todos menos el Host) tienen que estar ready.
        java.util.List<Player> guests = players.stream()
                .filter(p -> !p.getId().equals(room.getHostPlayerId()))
                .toList();
        boolean allReady = !players.isEmpty() && guests.stream().allMatch(Player::isReady);
        if (!allReady) {
            throw new IllegalStateException("Todos los jugadores deben estar listos para iniciar.");
        }

        try {
            room.setStatus(RoomStatus.ACTIVE);

            // Los ajustes se fijan ACÁ (no al crearse la sala): el Host puede
            // tocarlos en AJUSTES.EXE hasta el momento de arrancar, y en una
            // revancha puede elegir otros. Un cliente viejo que no los manda
            // (o una llamada directa a la API) cae al default de la sala.
            if (difficulty != null) {
                room.setDifficulty(difficulty);
            }
            if (keepBestPhoto != null) {
                room.setKeepBestPhoto(keepBestPhoto);
            }

            // 9 targets, uno por casillero — antes era un solo color para
            // toda la ronda, y bastaba con encontrar un objeto que matcheara
            // bien y sacarle la misma foto 9 veces. Con un color distinto
            // por foto, cada casillero obliga a salir a buscar de nuevo.
            room.setTargetHexes(generateTargetPalette(9, room.getDifficulty()));
            // Elegido por el Host en AJUSTES.EXE (botones aditivos +5/+30/+1H,
            // tope 45 min) — ver resolveTimeLimitMinutes más arriba. Encontrar
            // un objeto nuevo para cada uno de los 9 colores es bastante más
            // lento que reencuadrar el mismo objeto 9 veces, por eso el
            // default (5 min) ya es más largo que un timer de un solo target.
            int minutes = resolveTimeLimitMinutes(timeLimitMinutes);
            room.setEndsAt(Instant.now().plusSeconds(minutes * 60L));
            
            return roomRepository.save(room);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw new RoomAlreadyStartedException();
        }
    }
    @Transactional
    public Room restartRoom(String roomCode, UUID requestingPlayerId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);

        if (room.getStatus() != RoomStatus.COMPLETED) {
            throw new InvalidRoomStateException();
        }

        if (!requestingPlayerId.equals(room.getHostPlayerId())) {
            throw new IllegalStateException("Solo el dueño de la sala puede iniciar la revancha.");
        }

        List<Player> players = playerRepository.findByRoomId(room.getId());

        // Mismo criterio que handleDisconnect en una sala WAITING: quien
        // terminó desconectado se saca de la sala en vez de arrastrarlo a la
        // revancha — no podría marcarse "ready" y dejaría el lobby trabado
        // para siempre. Si el host estaba entre ellos, le pasamos la posta
        // al jugador conectado más antiguo (en la práctica no debería pasar,
        // porque quien llama a este método ya es el host y por lo tanto
        // está conectado).
        for (Player p : players) {
            if (!p.isConnected()) {
                boolean wasHost = p.getId().equals(room.getHostPlayerId());
                playerRepository.delete(p);
                if (wasHost) {
                    UUID newHostId = playerRepository
                            .findFirstByRoomIdAndIdNotOrderByCreatedAtAsc(room.getId(), p.getId())
                            .map(Player::getId)
                            .orElse(null);
                    room.setHostPlayerId(newHostId);
                }
            }
        }

        List<Player> remaining = playerRepository.findByRoomId(room.getId());
        if (remaining.isEmpty() || room.getHostPlayerId() == null) {
            throw new InvalidRoomStateException();
        }

        remaining.forEach(p -> p.setReady(false));
        playerRepository.saveAll(remaining);

        // Fotos de la ronda anterior — la revancha arranca con grilla
        // vacía. El totalScore no vive en Player, se recalcula solo al
        // sumar GridPhoto (ver RoomStateResponse.fromEntity), así que no
        // hace falta tocar nada de scores acá.
        gridPhotoRepository.deleteAll(gridPhotoRepository.findByRoomId(room.getId()));

        room.setStatus(RoomStatus.WAITING);
        room.setTargetHexes(null);
        room.setEndsAt(null);
        return roomRepository.save(room);
    }

@org.springframework.scheduling.annotation.Scheduled(fixedRate = 5000)
    @Transactional
    public void completeExpiredRooms() {
        List<Room> activeRooms = roomRepository.findByStatus(RoomStatus.ACTIVE);

        for (Room room : activeRooms) {
            if (room.getEndsAt() != null && Instant.now().isAfter(room.getEndsAt())) {
                room.setStatus(RoomStatus.COMPLETED);
                roomRepository.save(room);

                RoomStateResponse response = RoomStateResponse.fromEntity(
                        room,
                        playerRepository.findByRoomId(room.getId()),
                        gridPhotoRepository.findByRoomId(room.getId()));

                sseService.broadcastToRoom(room.getRoomCode(), "GAME_STATE", response);
            }
        }
    }
    @Transactional
    public RoomStateResponse handleDisconnect(String roomCode, UUID playerId) {
        Room room = roomRepository.findByRoomCode(roomCode).orElse(null);
        if (room == null) return null;
        Player player = playerRepository.findById(playerId).orElse(null);
        if (player == null) return null;

        if (room.getStatus() == RoomStatus.WAITING) {
            boolean wasHost = playerId.equals(room.getHostPlayerId());
            playerRepository.delete(player);

            if (wasHost) {
                UUID newHostId = playerRepository
                        .findFirstByRoomIdAndIdNotOrderByCreatedAtAsc(room.getId(), playerId)
                        .map(Player::getId)
                        .orElse(null);
                room.setHostPlayerId(newHostId);
                roomRepository.save(room);
            }
        } else {
            player.setConnected(false);
            playerRepository.save(player);
        }

        return RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));
    }

    /**
     * El Host echa a un jugador de la sala.
     *
     * OJO con el caso que esto cubre y el que no: un jugador cuyo stream SSE
     * se corta limpio en WAITING ya lo borra handleDisconnect solo, sin que
     * nadie haga nada. Lo que queda trabando la sala es el otro caso — el
     * que sigue registrado (emitter vivo, o todavía sin reapear) pero no va
     * a marcar "listo" nunca: pestaña de fondo dormida, alguien que dejó el
     * celular y se fue. Ahí startGame exige que TODOS los invitados estén
     * listos, y sin este endpoint la sala entera se queda esperando a
     * alguien que no vuelve.
     *
     * Solo en WAITING a propósito: es el único estado donde sacar a alguien
     * es una operación limpia — todavía no hay ninguna GridPhoto suya, así
     * que no hay imágenes de Cloudinary que borrar ni un podio ya calculado
     * que recalcular. Echar a mitad de partida abriría además la puerta a
     * que el Host saque al que va ganando.
     */
    @Transactional
    public RoomStateResponse kickPlayer(String roomCode, UUID targetPlayerId, UUID requestingPlayerId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);

        if (room.getStatus() != RoomStatus.WAITING) {
            throw new InvalidRoomStateException();
        }

        if (!requestingPlayerId.equals(room.getHostPlayerId())) {
            throw new IllegalStateException("Solo el dueño de la sala puede echar a un jugador.");
        }

        if (requestingPlayerId.equals(targetPlayerId)) {
            // El Host se va con "salir de la sala" (que además traspasa el
            // rol), no echándose a sí mismo — sin este guard, la sala podría
            // quedarse sin hostPlayerId y con gente adentro.
            throw new IllegalArgumentException("El host no puede echarse a sí mismo.");
        }

        Player target = playerRepository.findById(targetPlayerId)
                .orElseThrow(ResourceNotFoundException::new);

        if (!target.getRoom().getId().equals(room.getId())) {
            throw new ResourceNotFoundException();
        }

        playerRepository.delete(target);

        return RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));
    }

    // Mismo TTL que RoomCleanupService.cleanupOldRooms (createdAt, no
    // completedAt: la sala no guarda cuándo terminó la partida). Una sala
    // COMPLETED sigue viva en la base hasta esa limpieza horaria, así que
    // sin este chequeo un rejoin tardío la traía igual con su podio final
    // en vez de avisar que ya expiró.
    private static final long ROOM_TTL_HOURS = 3;

    private boolean isExpired(Room room) {
        return room.getStatus() == RoomStatus.COMPLETED
                || room.getCreatedAt().isBefore(LocalDateTime.now().minusHours(ROOM_TTL_HOURS));
    }

    /**
     * Se llama cada vez que se abre (o reabre) el stream SSE de un jugador.
     * Si venía marcado como desconectado (se cortó a mitad de partida y
     * volvió), lo repone. wasReconnect indica si hubo que tocar algo, para
     * que el controller decida si vale la pena avisarle al resto de la sala.
     */
    @Transactional
    public ReconnectResult handleReconnect(String roomCode, UUID playerId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);
        Player player = playerRepository.findById(playerId)
                .orElseThrow(ResourceNotFoundException::new);

        if (isExpired(room)) {
            throw new RoomExpiredException();
        }

        boolean wasReconnect = !player.isConnected();
        if (wasReconnect) {
            player.setConnected(true);
            playerRepository.save(player);
        }

        RoomStateResponse response = RoomStateResponse.fromEntity(
                room,
                playerRepository.findByRoomId(room.getId()),
                gridPhotoRepository.findByRoomId(room.getId()));

        return new ReconnectResult(response, wasReconnect);
    }

    public record ReconnectResult(RoomStateResponse state, boolean wasReconnect) {
    }
    /**
     * Resultado de una toma. `accepted` en false es el caso "el casillero ya
     * tenía una foto mejor y la sala está en conservar-la-mejor": la toma
     * nueva se descartó y `photo` es la que YA estaba (no la recién sacada).
     * El submittedScore es lo que puntuó el intento, aceptado o no — sin él
     * el jugador no tiene forma de saber por cuánto no llegó.
     */
    public record PhotoSubmission(GridPhoto photo, boolean accepted, BigDecimal submittedScore) {
    }

    // ------------------------------------------------------------------
    // submitPhoto está partido en fases A PROPÓSITO, y ninguna de las que
    // hace I/O de red corre con una conexión de la base en la mano.
    //
    // Antes esto era UN método @Transactional que adentro de la transacción
    // decodificaba la imagen y la subía a Cloudinary. La conexión JDBC queda
    // tomada desde que entra el método hasta que sale, así que cada jugador
    // subiendo una foto pinchaba una conexión del pool durante TODA la
    // subida — segundos, en el escenario real del juego (gente afuera, señal
    // mala, imágenes de hasta 5MB). Con el pool en su default de 10 y salas
    // de 8 jugadores, dos salas jugando a la vez lo vaciaban y cualquier otro
    // endpoint (crear sala, entre otros) moría con "Connection is not
    // available, request timed out after 30000ms".
    //
    // El orden importa:
    //   0. decodificar + promediar color   (sin transacción, CPU puro)
    //   1. leer y decidir                  (transacción corta)
    //   2. subir a Cloudinary              (SIN transacción)
    //   3. escribir el resultado           (transacción corta)
    //   4. borrar la imagen reemplazada    (SIN transacción, best-effort)
    //
    // La fase 1 NO muta nada, y eso es clave: con open-in-view activo el
    // EntityManager vive toda la request, así que una entidad ensuciada en la
    // fase 1 podría terminar flusheada por el commit de la fase 3 aunque la
    // subida haya fallado en el medio. Todas las mutaciones viven en la fase
    // 3, después de que la imagen subió bien — que es exactamente la
    // invariante que antes sostenía el rollback del @Transactional único.
    //
    // Las fases transaccionales van por TransactionTemplate y no por
    // @Transactional: son métodos privados de esta misma clase, y una llamada
    // interna no pasa por el proxy de Spring, así que la anotación quedaría
    // silenciosamente ignorada y no habría transacción ninguna.
    // ------------------------------------------------------------------
    public PhotoSubmission submitPhoto(String roomCode, UUID playerId, int slotIndex, String base64Payload) {
        // FASE 0 — decodificar y promediar el color. Es CPU sobre una imagen
        // de hasta 5MB: tampoco tiene por qué pasar con la conexión tomada.
        int[] photoRgb = extractAverageColor(base64Payload);

        // FASE 1 — leer estado y decidir. Transacción corta, sin escrituras.
        SubmissionPlan plan = txTemplate.execute(status ->
                planSubmission(roomCode, playerId, slotIndex, photoRgb));

        // Rebote por conservar-la-mejor: no se sube nada ni se escribe nada.
        if (!plan.needsUpload()) {
            return new PhotoSubmission(plan.existingPhoto(), false, plan.score());
        }

        // FASE 2 — la subida. Sin transacción: es acá donde se van los
        // segundos que antes mantenían pinchada la conexión del pool.
        UploadedImage uploaded = uploadImage(base64Payload, playerId, slotIndex);

        // FASE 3 — persistir. Si esto falla, la imagen recién subida no la
        // referencia nadie: se borra antes de propagar para no dejar un
        // huérfano quemando cuota. El diseño viejo tampoco la borraba en ese
        // caso (el rollback se llevaba la fila, no la imagen), así que de
        // paso esto tapa un agujero que ya existía.
        PhotoSubmission submission;
        try {
            submission = txTemplate.execute(status ->
                    persistSubmission(roomCode, playerId, slotIndex, plan, uploaded));
        } catch (RuntimeException e) {
            destroyQuietly(uploaded.publicId(), "recién subida, no se pudo persistir (jugador %s, slot %d)"
                    .formatted(playerId, slotIndex));
            throw e;
        }

        // FASE 4 — la imagen vieja del casillero ya no la referencia nadie: la
        // fila de GridPhoto es la misma y su publicId acaba de apuntar a la
        // nueva. Sin este destroy, cada repetición de un casillero dejaba un
        // huérfano que ni RoomCleanupService podía encontrar después (limpia
        // por el publicId de la fila, y ese ya se pisó). Va afuera de la fase
        // 3 por lo mismo que la subida: es una llamada de red.
        if (StringUtils.hasText(plan.replacedPublicId())
                && !plan.replacedPublicId().equals(uploaded.publicId())) {
            destroyQuietly(plan.replacedPublicId(), "reemplazada (jugador %s, slot %d)"
                    .formatted(playerId, slotIndex));
        }

        return submission;
    }

    /**
     * Lo que la fase de lectura decidió, en valores planos, para que la de
     * escritura no tenga que volver a razonarlo. {@code existingPhoto} solo se
     * usa en el camino del rebote, que devuelve la foto que YA estaba.
     */
    private record SubmissionPlan(
            boolean needsUpload,
            GridPhoto existingPhoto,
            String replacedPublicId,
            BigDecimal score,
            String capturedHex) {
    }

    private record UploadedImage(String url, String publicId) {
    }

    private SubmissionPlan planSubmission(String roomCode, UUID playerId, int slotIndex, int[] photoRgb) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);
        playerRepository.findById(playerId)
                .orElseThrow(ResourceNotFoundException::new);

        requireActiveRoom(room);

        List<String> targetHexes = room.getTargetHexes();
        if (slotIndex < 0 || slotIndex >= targetHexes.size()) {
            throw new InvalidRoomStateException();
        }
        int[] targetRgb = colorMath.hexToRgb(targetHexes.get(slotIndex));
        BigDecimal officialScore = colorMath.calculateMatchScore(targetRgb, photoRgb, room.getDifficulty());

        GridPhoto existing = gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, slotIndex).orElse(null);

        // Repetir un casillero es una acción normal desde que el Scanner deja
        // volver a un slot ya lleno. Si la sala juega en conservar-la-mejor y
        // la toma nueva no supera a la vieja, cortamos ACÁ: ni se sube a
        // Cloudinary. Descartarla después de subirla sería quemar cuota (y los
        // MB del jugador) para después tirar la imagen a la basura.
        if (existing != null && existing.getScore() != null
                && room.isKeepBestPhoto()
                && officialScore.compareTo(existing.getScore()) <= 0) {
            return new SubmissionPlan(false, existing, null, officialScore, null);
        }

        return new SubmissionPlan(
                true,
                existing,
                existing == null ? null : existing.getCloudinaryPublicId(),
                officialScore,
                colorMath.rgbToHex(photoRgb));
    }

    private PhotoSubmission persistSubmission(String roomCode, UUID playerId, int slotIndex,
            SubmissionPlan plan, UploadedImage uploaded) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(ResourceNotFoundException::new);
        Player player = playerRepository.findById(playerId)
                .orElseThrow(ResourceNotFoundException::new);

        // Se revalida: entre la fase 1 y acá pasó una subida entera, y en ese
        // rato el cronómetro pudo terminar o la sala pudo completarse. El
        // diseño viejo validaba una sola vez ANTES de la subida y escribía
        // igual, así que una foto podía aterrizar en una sala ya cerrada y
        // aparecer recién después del podio.
        requireActiveRoom(room);

        // Se re-busca en vez de reusar plan.existingPhoto(): es una instancia
        // fresca y administrada, y cubre el caso de que la fila se haya
        // borrado mientras subía la imagen.
        GridPhoto photo = gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, slotIndex)
                .orElseGet(GridPhoto::new);

        photo.setPlayer(player);
        photo.setRoom(room);
        photo.setSlotIndex(slotIndex);
        photo.setScore(plan.score());
        photo.setCapturedHex(plan.capturedHex());
        photo.setCloudinaryUrl(uploaded.url());
        photo.setCloudinaryPublicId(uploaded.publicId());

        GridPhoto savedPhoto = gridPhotoRepository.save(photo);

        checkForEarlyCompletion(room);
        return new PhotoSubmission(savedPhoto, true, plan.score());
    }

    private void requireActiveRoom(Room room) {
        if (room.getStatus() != RoomStatus.ACTIVE || Instant.now().isAfter(room.getEndsAt())) {
            throw new InvalidRoomStateException();
        }
    }

    private UploadedImage uploadImage(String base64Payload, UUID playerId, int slotIndex) {
        try {
            String cleanBase64 = base64Payload.contains(",") ? base64Payload.split(",")[1] : base64Payload;
            byte[] imageBytes = Base64.getDecoder().decode(cleanBase64);
            Map uploadResult = cloudinary.uploader().upload(imageBytes, ObjectUtils.emptyMap());
            return new UploadedImage(
                    (String) uploadResult.get("secure_url"),
                    (String) uploadResult.get("public_id"));
        } catch (Exception e) {
            // Antes esto solo logueaba un warning y seguía de largo: la foto
            // quedaba guardada en la base con cloudinaryUrl null, el endpoint
            // devolvía 200 igual, y el frontend avanzaba nextSlot como si el
            // casillero estuviera completo. El jugador quedaba con un slot
            // roto y sin forma de reintentarlo, porque nextSlot nunca
            // retrocede. Ahora se propaga y el frontend recibe un error real,
            // que ScannerView ya sabe manejar (toast "ERROR AL ENVIAR" + no
            // avanza de slot). Nada se escribió todavía en la base: la fase de
            // escritura viene después de esta.
            log.error("No se pudo subir la imagen a Cloudinary para el jugador {} (slot {})", playerId, slotIndex, e);
            throw new PhotoUploadFailedException();
        }
    }

    /**
     * Un huérfano en Cloudinary no justifica tirarle un error al jugador ni
     * hacer rollback de una toma que ya entró bien: se loguea y se sigue.
     */
    private void destroyQuietly(String publicId, String reason) {
        try {
            cloudinary.uploader().destroy(publicId, ObjectUtils.emptyMap());
        } catch (Exception e) {
            log.warn("No se pudo borrar de Cloudinary la imagen {} — {}", publicId, reason, e);
        }
    }

    private void checkForEarlyCompletion(Room room) {
        if (room.getStatus() != RoomStatus.ACTIVE) return;

        List<Player> players = playerRepository.findByRoomId(room.getId());
        List<GridPhoto> photos = gridPhotoRepository.findByRoomId(room.getId());

        boolean everyoneFinished = !players.isEmpty() && players.stream()
                .allMatch(p -> photos.stream()
                        .filter(ph -> ph.getPlayer().getId().equals(p.getId()))
                        .count() >= 9);

        if (everyoneFinished) {
            room.setStatus(RoomStatus.COMPLETED);
            roomRepository.save(room);
        }
    }
    

    private int[] extractAverageColor(String base64Payload) {
        try {
            String cleanBase64 = base64Payload.contains(",") ? base64Payload.split(",")[1] : base64Payload;
            byte[] imageBytes = Base64.getDecoder().decode(cleanBase64);
            
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (img == null) {
                throw new IllegalArgumentException("Payload is not a valid image format.");
            }

            int centerX = img.getWidth() / 2;
            int centerY = img.getHeight() / 2;
            int size = 10;
            
            int startX = Math.max(0, centerX - size / 2);
            int startY = Math.max(0, centerY - size / 2);
            int endX = Math.min(img.getWidth(), startX + size);
            int endY = Math.min(img.getHeight(), startY + size);

            long r = 0, g = 0, b = 0;
            int count = 0;
            
            for (int x = startX; x < endX; x++) {
                for (int y = startY; y < endY; y++) {
                    int rgb = img.getRGB(x, y);
                    r += (rgb >> 16) & 0xFF;
                    g += (rgb >> 8) & 0xFF;
                    b += rgb & 0xFF;
                    count++;
                }
            }
            
            if (count == 0) return new int[]{0, 0, 0};
            return new int[]{ (int)(r/count), (int)(g/count), (int)(b/count) };
            
        } catch (IOException e) {
            throw new RuntimeException("Failed to decode image payload", e);
        }
    }

    // Genera `count` colores repartidos parejo en el círculo cromático (cada
    // 360/count grados) a partir de un punto de arranque al azar, en vez de
    // `count` tiradas random independientes — random puro puede darte 3
    // tonos de azul casi iguales y ningún verde en toda la ronda. Satura-
    // ción y luminosidad quedan acotadas para que el color siga siendo
    // "encontrable": nada casi blanco, casi negro, o tan desaturado que se
    // vea gris.
    //
    // CASUAL angosta esas bandas hacia el centro (saturación 35-65% en vez
    // de 55-90%): un naranja saturadísimo o un violeta eléctrico existen en
    // una pantalla pero casi no existen en una cocina o en una plaza, que es
    // donde el jugador tiene que salir a buscarlos. NORMAL mantiene el rango
    // original, con colores más difíciles de encontrar en objetos reales.
    private List<String> generateTargetPalette(int count, ScanDifficulty difficulty) {
        boolean casual = difficulty == ScanDifficulty.CASUAL;
        double saturationBase = casual ? 0.35 : 0.55;
        double saturationSpread = casual ? 0.30 : 0.35;
        double lightnessBase = casual ? 0.45 : 0.40;
        double lightnessSpread = casual ? 0.20 : 0.25;

        java.security.SecureRandom random = new java.security.SecureRandom();
        double startHue = random.nextDouble() * 360;
        List<String> palette = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double hue = (startHue + i * (360.0 / count)) % 360;
            double saturation = saturationBase + random.nextDouble() * saturationSpread;
            double lightness = lightnessBase + random.nextDouble() * lightnessSpread;
            palette.add(hslToHex(hue, saturation, lightness));
        }
        return palette;
    }

    private String hslToHex(double h, double s, double l) {
        double c = (1 - Math.abs(2 * l - 1)) * s;
        double x = c * (1 - Math.abs((h / 60.0) % 2 - 1));
        double m = l - c / 2;
        double r, g, b;
        if (h < 60) { r = c; g = x; b = 0; }
        else if (h < 120) { r = x; g = c; b = 0; }
        else if (h < 180) { r = 0; g = c; b = x; }
        else if (h < 240) { r = 0; g = x; b = c; }
        else if (h < 300) { r = x; g = 0; b = c; }
        else { r = c; g = 0; b = x; }
        int ri = (int) Math.round((r + m) * 255);
        int gi = (int) Math.round((g + m) * 255);
        int bi = (int) Math.round((b + m) * 255);
        return String.format("#%02X%02X%02X", ri, gi, bi);
    }
}