package com.hex.hex_backend.service;

import com.hex.hex_backend.domain.enums.ScanDifficulty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Service
public class ColorMathService {

    private static final double MAX_DISTANCE = 441.6729559300637;

    // Umbral a partir del cual el score se "suaviza" hacia 100 (ver abajo):
    // acercarse el último tramo es lo más difícil de todo, así que ese tramo
    // se premia en vez de castigarlo linealmente.
    private static final double NORMAL_SMOOTHING_THRESHOLD = 88.0;
    private static final double CASUAL_SMOOTHING_THRESHOLD = 80.0;

    // CASUAL divide la distancia real antes de convertirla en score: estar a
    // 100 de distancia puntúa como si estuvieras a ~74. No es un bonus plano
    // sumado al final (eso rompería el tope de 100 y aplastaría la
    // diferencia entre una toma buena y una excelente) — es la misma curva,
    // más perdonadora en todo el rango.
    private static final double CASUAL_TOLERANCE_FACTOR = 1.35;

    public BigDecimal calculateMatchScore(int[] targetRgb, int[] photoRgb) {
        return calculateMatchScore(targetRgb, photoRgb, ScanDifficulty.NORMAL);
    }

    public BigDecimal calculateMatchScore(int[] targetRgb, int[] photoRgb, ScanDifficulty difficulty) {
        if (targetRgb.length != 3 || photoRgb.length != 3) {
            throw new IllegalArgumentException("RGB arrays must have exactly 3 elements.");
        }

        ScanDifficulty mode = difficulty == null ? ScanDifficulty.NORMAL : difficulty;

        double distance = Math.sqrt(
            Math.pow(targetRgb[0] - photoRgb[0], 2) +
            Math.pow(targetRgb[1] - photoRgb[1], 2) +
            Math.pow(targetRgb[2] - photoRgb[2], 2)
        );

        if (mode == ScanDifficulty.CASUAL) {
            distance = distance / CASUAL_TOLERANCE_FACTOR;
        }

        double rawScore = (1 - (distance / MAX_DISTANCE)) * 100;
        double threshold = mode == ScanDifficulty.CASUAL
                ? CASUAL_SMOOTHING_THRESHOLD
                : NORMAL_SMOOTHING_THRESHOLD;
        double finalScore;

        if (rawScore >= threshold) {
            double smoothedScore = rawScore + ((100.0 - rawScore) * 0.5);
            finalScore = Math.min(100.0, smoothedScore);
        } else {
            finalScore = Math.max(0.0, rawScore);
        }

        return BigDecimal.valueOf(finalScore).setScale(2, RoundingMode.HALF_UP);
    }
    
    public int[] hexToRgb(String hex) {
        String cleanHex = hex.replace("#", "");
        if (!cleanHex.matches("^[0-9A-Fa-f]{6}$")) {
            throw new IllegalArgumentException("Invalid Hex color format.");
        }
        return new int[]{
            Integer.valueOf(cleanHex.substring(0, 2), 16),
            Integer.valueOf(cleanHex.substring(2, 4), 16),
            Integer.valueOf(cleanHex.substring(4, 6), 16)
        };
    }

    // La inversa de hexToRgb — hace falta para persistir el color promedio
    // real que capturó cada foto (ver GridPhoto.capturedHex), no solo
    // usarlo de paso para calcular el score y descartarlo.
    public String rgbToHex(int[] rgb) {
        return String.format("#%02X%02X%02X", rgb[0], rgb[1], rgb[2]);
    }
}