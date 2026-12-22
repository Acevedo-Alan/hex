package com.hex.hex_backend.service;

import com.hex.hex_backend.domain.dto.PlayerDto;
import com.hex.hex_backend.domain.dto.RoomStateResponse;
import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.exception.RoomExpiredException;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Cortes, reconexiones y salidas, contra una base real (H2). */
@SpringBootTest
class RoomServiceReconnectTest {

    @Autowired private RoomService roomService;
    @Autowired private RoomSseService sseService;
    @Autowired private RoomRepository roomRepository;
    @Autowired private PlayerRepository playerRepository;
    @Autowired private JdbcTemplate jdbc;

    private String code;
    private UUID roomId;
    private UUID host;
    private UUID guest;

    @BeforeEach
    void setUp() {
        Room room = roomService.createRoom();
        code = room.getRoomCode();
        roomId = room.getId();
        host = addPlayer(room, "HOST");
        guest = addPlayer(room, "GUEST");
        room.setHostPlayerId(host);
        roomRepository.save(room);
    }

    private UUID addPlayer(Room room, String nickname) {
        Player player = new Player();
        player.setNickname(nickname);
        player.setRoom(room);
        return playerRepository.save(player).getId();
    }

    private void setStatus(RoomStatus status) {
        Room room = roomRepository.findByRoomCode(code).orElseThrow();
        room.setStatus(status);
        roomRepository.save(room);
    }

    private void disconnectedSince(UUID playerId, int secondsAgo) {
        roomService.handleDisconnect(code, playerId);
        Player player = playerRepository.findById(playerId).orElseThrow();
        player.setDisconnectedAt(Instant.now().minusSeconds(secondsAgo));
        playerRepository.save(player);
    }

    private UUID currentHost() {
        return roomRepository.findByRoomCode(code).orElseThrow().getHostPlayerId();
    }

    @Test
    @DisplayName("el host que sale un momento de la sala de espera vuelve y sigue siendo host")
    void hostSurvivesShortDrop() {
        RoomStateResponse state = roomService.handleDisconnect(code, host);
        assertThat(state.getPlayers()).filteredOn(p -> p.getId().equals(host))
                .extracting(PlayerDto::isConnected).containsExactly(false);

        roomService.removeStaleWaitingPlayers();
        RoomService.ReconnectResult back = roomService.handleReconnect(code, host);

        assertThat(back.wasReconnect()).isTrue();
        assertThat(currentHost()).isEqualTo(host);
        assertThat(playerRepository.findById(host).orElseThrow().getDisconnectedAt()).isNull();
    }

    @Test
    @DisplayName("pasado el margen se lo saca y el rol pasa a otro")
    void removedAfterGrace() {
        disconnectedSince(host, 61);

        roomService.removeStaleWaitingPlayers();

        assertThat(playerRepository.findById(host)).isEmpty();
        assertThat(currentHost()).isEqualTo(guest);
    }

    @Test
    @DisplayName("si está conectado pero quedó mal marcado, se corrige en vez de borrarlo")
    void healsWronglyMarkedPlayer() {
        disconnectedSince(guest, 61);
        sseService.subscribe(code, guest, "s", () -> {});

        roomService.removeStaleWaitingPlayers();

        assertThat(playerRepository.findById(guest).orElseThrow().isConnected()).isTrue();
        sseService.close(code, guest);
    }

    @Test
    @DisplayName("en plena partida nadie se borra por desconectarse")
    void neverRemovedDuringGame() {
        setStatus(RoomStatus.ACTIVE);
        disconnectedSince(guest, 600);

        roomService.removeStaleWaitingPlayers();

        assertThat(playerRepository.findById(guest)).isPresent();
    }

    @Test
    @DisplayName("tocar salir en la espera libera el lugar al instante y prefiere un host conectado")
    void leaveIsImmediate() {
        UUID third = addPlayer(roomRepository.findByRoomCode(code).orElseThrow(), "THIRD");
        roomService.handleDisconnect(code, guest);

        RoomStateResponse state = roomService.leaveRoom(code, host);

        assertThat(state.getPlayers()).extracting(PlayerDto::getId).containsExactlyInAnyOrder(guest, third);
        assertThat(currentHost()).isEqualTo(third);
        assertThat(roomService.leaveRoom(code, host)).isNull();
    }

    @Test
    @DisplayName("al podio se puede volver, hasta que la sala vence")
    void completedRoomAcceptsReconnectUntilTtl() {
        setStatus(RoomStatus.COMPLETED);
        assertThat(roomService.handleReconnect(code, guest).state().getStatus()).isEqualTo(RoomStatus.COMPLETED);

        jdbc.update("update rooms set created_at = ? where id = ?", LocalDateTime.now().minusHours(4), roomId);
        assertThatThrownBy(() -> roomService.handleReconnect(code, guest)).isInstanceOf(RoomExpiredException.class);
    }

    @Test
    @DisplayName("la revancha conserva a quien salió recién y saca a quien se fue hace rato")
    void restartKeepsRecentlyDisconnected() {
        UUID longGone = addPlayer(roomRepository.findByRoomCode(code).orElseThrow(), "GONE");
        setStatus(RoomStatus.COMPLETED);
        roomService.handleDisconnect(code, guest);
        disconnectedSince(longGone, 61);

        roomService.restartRoom(code, host);

        assertThat(playerRepository.findByRoomId(roomId)).extracting(Player::getId)
                .containsExactlyInAnyOrder(host, guest);
    }
}
