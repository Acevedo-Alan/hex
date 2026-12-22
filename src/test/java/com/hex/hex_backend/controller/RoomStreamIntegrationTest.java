package com.hex.hex_backend.controller;

import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import com.hex.hex_backend.service.RoomService;
import com.hex.hex_backend.service.RoomSseService;
import com.hex.hex_backend.service.SessionTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** El ciclo de vida del stream contra Tomcat y sockets de verdad. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RoomStreamIntegrationTest {

    @Value("${local.server.port}") private int port;
    @Autowired private RoomService roomService;
    @Autowired private RoomSseService sseService;
    @Autowired private SessionTokenService tokens;
    @Autowired private RoomRepository roomRepository;
    @Autowired private PlayerRepository playerRepository;

    private String code;
    private UUID playerId;

    @BeforeEach
    void setUp() {
        Room room = roomService.createRoom();
        code = room.getRoomCode();
        Player player = new Player();
        player.setNickname("ANA");
        player.setRoom(room);
        playerId = playerRepository.save(player).getId();
        room.setHostPlayerId(playerId);
        roomRepository.save(room);
    }

    // Un stream abierto demora 30 s el apagado del server.
    @AfterEach
    void tearDown() {
        sseService.close(code, playerId);
    }

    private String cookie() {
        return SessionTokenService.COOKIE_NAME + "=" + tokens.issue(playerId);
    }

    /** Abre el stream y espera el evento indicado. */
    private Socket openStream(String expectedEvent) throws Exception {
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(5000);
        socket.getOutputStream().write(("GET /api/v1/rooms/" + code + "/stream/" + playerId + " HTTP/1.1\r\n"
                + "Host: localhost\r\nAccept: text/event-stream\r\nCookie: " + cookie() + "\r\n\r\n").getBytes());
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.equals("event:" + expectedEvent)) return socket;
        }
        throw new AssertionError("El stream terminó sin " + expectedEvent);
    }

    private boolean connected() {
        return playerRepository.findById(playerId).orElseThrow().isConnected();
    }

    /** El server solo nota un socket muerto al escribirle: por eso el heartbeat. */
    private boolean eventually(BooleanSupplier condition) throws InterruptedException {
        Instant limit = Instant.now().plus(Duration.ofSeconds(8));
        while (Instant.now().isBefore(limit)) {
            if (condition.getAsBoolean()) return true;
            sseService.heartbeat();
            Thread.sleep(100);
        }
        return false;
    }

    @Test
    @DisplayName("un corte marca desconectado sin borrar, y al reabrir vuelve")
    void dropAndReturn() throws Exception {
        Socket first = openStream("GAME_STATE");
        first.setSoLinger(true, 0);
        first.close();
        assertThat(eventually(() -> !connected())).isTrue();

        try (Socket second = openStream("GAME_STATE")) {
            assertThat(connected()).isTrue();
        }
    }

    @Test
    @DisplayName("reabrir antes de que muera el stream viejo no deja al jugador desconectado")
    void overlappingStreams() throws Exception {
        Socket old = openStream("GAME_STATE");
        try (Socket current = openStream("GAME_STATE")) {
            old.close();
            for (int i = 0; i < 15; i++) {
                sseService.heartbeat();
                Thread.sleep(100);
            }
            assertThat(sseService.isConnected(code, playerId)).isTrue();
            assertThat(connected()).isTrue();
        }
    }

    @Test
    @DisplayName("una sala terminada manda su estado al reconectar, no FATAL_ERROR")
    void completedRoomStreams() throws Exception {
        Room room = roomRepository.findByRoomCode(code).orElseThrow();
        room.setStatus(RoomStatus.COMPLETED);
        roomRepository.save(room);

        openStream("GAME_STATE").close();
    }

    @Test
    @DisplayName("/leave borra al instante y exige la cookie del jugador")
    void leaveEndpoint() throws Exception {
        assertThat(leave(null)).isEqualTo(401);
        assertThat(playerRepository.findById(playerId)).isPresent();

        assertThat(leave(cookie())).isEqualTo(204);
        assertThat(playerRepository.findById(playerId)).isEmpty();
        assertThat(leave(cookie())).isEqualTo(204);
    }

    private int leave(String cookie) throws Exception {
        HttpURLConnection request = (HttpURLConnection) URI.create("http://localhost:" + port
                + "/api/v1/rooms/" + code + "/leave?playerId=" + playerId).toURL().openConnection();
        request.setRequestMethod("POST");
        if (cookie != null) request.setRequestProperty("Cookie", cookie);
        return request.getResponseCode();
    }
}
