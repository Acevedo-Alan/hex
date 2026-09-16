package com.hex.hex_backend.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.hex.hex_backend.domain.entity.GridPhoto;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.repository.GridPhotoRepository;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomCleanupService {

    private final RoomRepository roomRepository;
    private final PlayerRepository playerRepository;
    private final GridPhotoRepository gridPhotoRepository;
    private final Cloudinary cloudinary;
    private final TransactionTemplate txTemplate;

    // Mismo problema (y misma solución) que RoomService.submitPhoto: esto era
    // un único método @Transactional que adentro de la transacción llamaba a
    // Cloudinary UNA VEZ POR FOTO, en serie. Una limpieza de varias salas con
    // sus 9 casilleros cada una dejaba una conexión del pool tomada durante
    // todo el barrido, que puede ser minutos si Cloudinary responde lento.
    // Ahora la red pasa afuera de cualquier transacción y las dos fases que
    // tocan la base son cortas.
    @Scheduled(cron = "0 0 * * * *")
    public void cleanupOldRooms() {
        log.info("Iniciando cronjob de limpieza de salas antiguas...");

        LocalDateTime threshold = LocalDateTime.now().minusHours(3);

        // FASE 1 (transacción corta) — qué hay que borrar. Se sacan los
        // publicId acá adentro, mientras las entidades siguen administradas.
        CleanupBatch batch = txTemplate.execute(status -> {
            List<Room> oldRooms = roomRepository.findByCreatedAtBefore(threshold);
            if (oldRooms.isEmpty()) {
                return new CleanupBatch(List.of(), List.of());
            }
            List<String> publicIds = gridPhotoRepository.findByRoomIn(oldRooms).stream()
                    .map(this::resolvePublicId)
                    .filter(StringUtils::hasText)
                    .toList();
            return new CleanupBatch(oldRooms.stream().map(Room::getId).toList(), publicIds);
        });

        if (batch.roomIds().isEmpty()) {
            log.info("No se encontraron salas para limpiar.");
            return;
        }

        log.info("Se encontraron {} salas para eliminar ({} imágenes).",
                batch.roomIds().size(), batch.publicIds().size());

        // FASE 2 (SIN transacción) — la parte lenta.
        batch.publicIds().forEach(publicId -> {
            try {
                cloudinary.uploader().destroy(publicId, ObjectUtils.emptyMap());
            } catch (Exception e) {
                log.warn("No se pudo borrar la imagen {} de Cloudinary", publicId, e);
            }
        });

        // FASE 3 (transacción corta) — borrar las filas. Se recargan por ID en
        // vez de reusar las entidades de la fase 1 (ya desprendidas) y en vez
        // de repetir la query por fecha, que a esta altura podría traer salas
        // que envejecieron durante la fase 2 y cuyas imágenes NO se limpiaron
        // en esta corrida: borrarlas acá las dejaría huérfanas en Cloudinary
        // sin que nadie pueda encontrarlas después. Esas caen en la corrida
        // siguiente, con su limpieza de imágenes incluida.
        txTemplate.executeWithoutResult(status -> {
            List<Room> rooms = roomRepository.findAllById(batch.roomIds());
            if (rooms.isEmpty()) {
                return;
            }
            gridPhotoRepository.deleteByRoomIn(rooms);
            playerRepository.deleteByRoomIn(rooms);
            roomRepository.deleteAll(rooms);
        });

        log.info("Limpieza de salas completada con éxito.");
    }

    private record CleanupBatch(List<UUID> roomIds, List<String> publicIds) {
    }

    private String resolvePublicId(GridPhoto photo) {
        if (StringUtils.hasText(photo.getCloudinaryPublicId())) {
            return photo.getCloudinaryPublicId();
        }

        if (!StringUtils.hasText(photo.getCloudinaryUrl())) {
            return null;
        }

        try {
            URI uri = new URI(photo.getCloudinaryUrl());
            String path = uri.getPath();
            if (!path.contains("/upload/")) {
                return null;
            }

            String[] segments = path.split("/");
            int uploadIndex = -1;
            for (int i = 0; i < segments.length; i++) {
                if ("upload".equals(segments[i])) {
                    uploadIndex = i;
                    break;
                }
            }

            if (uploadIndex < 0 || uploadIndex + 1 >= segments.length) {
                return null;
            }

            int startIndex = uploadIndex + 1;
            if (segments[startIndex].matches("v\\d+")) {
                startIndex++;
            }

            StringBuilder publicId = new StringBuilder();
            for (int i = startIndex; i < segments.length; i++) {
                String segment = segments[i];
                if (StringUtils.hasText(segment)) {
                    if (publicId.length() > 0) {
                        publicId.append('/');
                    }
                    publicId.append(segment);
                }
            }

            if (publicId.length() == 0) {
                return null;
            }

            return publicId.toString().replaceFirst("\\.[^.]+$", "");
        } catch (URISyntaxException e) {
            return null;
        }
    }
}