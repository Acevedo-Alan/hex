package com.hex.hex_backend.domain.enums;

/**
 * Modo de juego, elegido por el Host en AJUSTES.EXE antes de arrancar. Solo
 * cambia qué targets se generan al iniciar (ver RoomService.startGame): el
 * score, los casilleros y el podio funcionan igual en los dos.
 *
 * CLASSIC: 9 casilleros, 9 colores repartidos en el círculo cromático.
 * SINGLE_COLOR: el mismo color en los 9. La consigna es encontrar 9 objetos
 * DISTINTOS, pero el servidor no lo controla a propósito: dos paredes del
 * mismo color dan fotos casi iguales, y rechazar por parecido castigaría
 * jugadas válidas. La regla se muestra en pantalla y las fotos quedan a la
 * vista de todos en el podio.
 */
public enum GameMode {
    CLASSIC,
    SINGLE_COLOR
}
