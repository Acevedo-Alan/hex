package com.hex.hex_backend.domain.dto;

import com.hex.hex_backend.service.RoomService.PhotoSubmission;
import lombok.Data;

import java.math.BigDecimal;

/**
 * Respuesta de POST /{roomCode}/photos. Antes este endpoint devolvía un
 * PhotoDto pelado, que alcanzaba cuando una toma siempre pisaba a la
 * anterior. Con la sala en conservar-la-mejor (Room.keepBestPhoto) una toma
 * puede rebotar, y el que la sacó necesita saberlo: `photo` es la que quedó
 * en el casillero (puede ser la vieja) y `submittedScore` es lo que puntuó
 * ESTE intento, así el jugador ve por cuánto no llegó.
 *
 * El evento SSE PHOTO_UPLOADED sigue llevando un PhotoDto pelado a propósito:
 * al resto de la sala solo le importa el estado resultante del casillero, no
 * el detalle de un intento ajeno que ni siquiera cambió nada.
 */
@Data
public class PhotoSubmitResponse {
    private PhotoDto photo;
    private boolean accepted;
    private BigDecimal submittedScore;

    public static PhotoSubmitResponse fromSubmission(PhotoSubmission submission) {
        PhotoSubmitResponse response = new PhotoSubmitResponse();
        response.setPhoto(PhotoDto.fromEntity(submission.photo()));
        response.setAccepted(submission.accepted());
        response.setSubmittedScore(submission.submittedScore());
        return response;
    }
}
