package com.hex.hex_backend.service;

import com.hex.hex_backend.domain.dto.RoomStateResponse;
import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.GameMode;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.domain.enums.ScanDifficulty;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Targets que genera cada modo de juego, contra una base real (H2). */
@SpringBootTest
class RoomServiceGameModeTest {

    @Autowired private RoomService roomService;
    @Autowired private RoomRepository roomRepository;
    @Autowired private PlayerRepository playerRepository;

    private String code;
    private UUID host;

    @BeforeEach
    void setUp() {
        Room room = roomService.createRoom();
        code = room.getRoomCode();
        Player player = new Player();
        player.setNickname("HOST");
        player.setRoom(room);
        // Conectado: la revancha saca de la sala a los que no lo están.
        player.setConnected(true);
        host = playerRepository.save(player).getId();
        room.setHostPlayerId(host);
        roomRepository.save(room);
    }

    private Room start(ScanDifficulty difficulty, GameMode mode) {
        roomService.startGame(code, host, 5, difficulty, true, mode);
        // Releída de la base: así se prueba también lo que quedó guardado.
        return roomRepository.findByRoomCode(code).orElseThrow();
    }

    private void rematch() {
        Room room = roomRepository.findByRoomCode(code).orElseThrow();
        room.setStatus(RoomStatus.COMPLETED);
        roomRepository.save(room);
        roomService.restartRoom(code, host);
    }

    @Test
    @DisplayName("CLASSIC genera 9 colores distintos")
    void classicHasNineDifferentColors() {
        assertThat(start(null, GameMode.CLASSIC).getTargetHexes()).hasSize(9).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("SINGLE_COLOR repite un solo color en los 9 casilleros, en las dos dificultades")
    void singleColorRepeatsTheSameColor() {
        for (ScanDifficulty difficulty : ScanDifficulty.values()) {
            Room room = start(difficulty, GameMode.SINGLE_COLOR);
            assertThat(room.getTargetHexes()).hasSize(9).containsOnly(room.getTargetHexes().get(0));
            assertThat(room.getTargetHexes().get(0)).matches("#[0-9A-F]{6}");
            assertThat(RoomStateResponse.fromEntity(room, List.of(), List.of()).getGameMode())
                    .isEqualTo(GameMode.SINGLE_COLOR);
            rematch();
        }
    }

    @Test
    @DisplayName("Un cliente viejo que no manda el modo juega CLASSIC")
    void missingModeFallsBackToClassic() {
        Room room = start(null, null);
        assertThat(room.getGameMode()).isEqualTo(GameMode.CLASSIC);
        assertThat(room.getTargetHexes()).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("La revancha puede cambiar de modo")
    void rematchCanSwitchMode() {
        start(null, GameMode.SINGLE_COLOR);
        rematch();
        Room room = start(null, GameMode.CLASSIC);
        assertThat(room.getGameMode()).isEqualTo(GameMode.CLASSIC);
        assertThat(room.getTargetHexes()).doesNotHaveDuplicates();
    }
}
