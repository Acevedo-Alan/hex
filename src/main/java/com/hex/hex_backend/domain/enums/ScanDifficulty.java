package com.hex.hex_backend.domain.enums;

/**
 * Dificultad de escaneo, elegida por el Host en AJUSTES.EXE antes de
 * arrancar. Afecta dos cosas distintas, las dos en el momento de la partida:
 *
 * 1. La paleta de targets que se genera al iniciar (ver
 *    RoomService.generateTargetPalette) — CASUAL usa colores más "encontrables"
 *    en el mundo real (menos saturados, luminosidad media) en vez de neones
 *    que solo existen en una pantalla.
 * 2. Qué tan estricto es el score de cada foto (ver
 *    ColorMathService.calculateMatchScore) — CASUAL perdona más el estar cerca.
 *
 * OJO: por eso mismo los scores de una ronda CASUAL no son comparables con
 * los de una NORMAL. Se guarda en la sala (Room.difficulty) para que el
 * cálculo de cada foto sepa bajo qué régimen se jugó, incluso si el Host
 * cambia el ajuste después para la revancha.
 */
public enum ScanDifficulty {
    NORMAL,
    CASUAL
}
