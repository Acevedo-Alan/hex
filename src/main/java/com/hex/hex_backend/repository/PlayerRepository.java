package com.hex.hex_backend.repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;

@Repository
public interface PlayerRepository extends JpaRepository<Player, UUID> {
    List<Player> findByRoomId(UUID roomId);
    void deleteByRoomIn(List<Room> rooms);
    List<Player> findByConnectedFalseAndDisconnectedAtBeforeAndRoom_Status(Instant threshold, RoomStatus status);

    // Borrado condicional en un solo statement: si el jugador se reconectó
    // entre que lo leímos y ahora, no borra nada y devuelve 0.
    @Modifying(flushAutomatically = true)
    @Query("delete from Player p where p.id = :id and p.connected = false and p.disconnectedAt < :threshold")
    int deleteIfStillDisconnected(@Param("id") UUID id, @Param("threshold") Instant threshold);
}