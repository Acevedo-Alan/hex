package com.hex.hex_backend.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import com.hex.hex_backend.domain.entity.GridPhoto;
import com.hex.hex_backend.domain.entity.Player;
import com.hex.hex_backend.domain.entity.Room;
import com.hex.hex_backend.domain.enums.RoomStatus;
import com.hex.hex_backend.exception.PhotoUploadFailedException;
import com.hex.hex_backend.repository.GridPhotoRepository;
import com.hex.hex_backend.repository.PlayerRepository;
import com.hex.hex_backend.repository.RoomRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cobertura del reparto en fases de {@link RoomService#submitPhoto}.
 *
 * El punto de estos tests NO es el scoring (eso es de ColorMathService) sino
 * la frontera transaccional: que la subida a Cloudinary pase ANTES de tocar la
 * base y fuera de cualquier transacción. Esa inversión es la que arregla el
 * agotamiento del pool de Hikari ("Connection is not available, request timed
 * out") que tiraba abajo hasta el crear-sala mientras alguien subía fotos.
 *
 * Las fases transaccionales reales van por TransactionTemplate; acá se stubea
 * para que ejecute el callback derecho, así el test mide el ORDEN de las
 * llamadas sin necesitar una base ni un TransactionManager de verdad.
 */
class RoomServiceSubmitPhotoTest {

    private static final String ROOM_CODE = "AB12C";

    private RoomRepository roomRepository;
    private PlayerRepository playerRepository;
    private GridPhotoRepository gridPhotoRepository;
    private ColorMathService colorMath;
    private Cloudinary cloudinary;
    private Uploader uploader;
    private RoomService roomService;

    private UUID playerId;
    private Room room;
    private Player player;
    private String imageBase64;

    @BeforeEach
    void setUp() throws IOException {
        roomRepository = mock(RoomRepository.class);
        playerRepository = mock(PlayerRepository.class);
        gridPhotoRepository = mock(GridPhotoRepository.class);
        colorMath = mock(ColorMathService.class);
        cloudinary = mock(Cloudinary.class);
        uploader = mock(Uploader.class);
        RoomSseService sseService = mock(RoomSseService.class);
        PinGeneratorService pinGenerator = mock(PinGeneratorService.class);

        when(cloudinary.uploader()).thenReturn(uploader);

        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        roomService = new RoomService(roomRepository, playerRepository, gridPhotoRepository,
                pinGenerator, colorMath, cloudinary, sseService, txTemplate);

        playerId = UUID.randomUUID();

        room = new Room();
        room.setRoomCode(ROOM_CODE);
        room.setStatus(RoomStatus.ACTIVE);
        room.setEndsAt(Instant.now().plusSeconds(600));
        room.setTargetHexes(IntStream.range(0, 9).mapToObj(i -> "#00FF00").toList());

        player = new Player();
        player.setNickname("ALAN");
        player.setRoom(room);

        when(roomRepository.findByRoomCode(ROOM_CODE)).thenReturn(Optional.of(room));
        when(playerRepository.findById(playerId)).thenReturn(Optional.of(player));
        when(playerRepository.findByRoomId(any())).thenReturn(List.of());
        when(gridPhotoRepository.findByRoomId(any())).thenReturn(List.of());
        when(gridPhotoRepository.save(any(GridPhoto.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(colorMath.hexToRgb(anyString())).thenReturn(new int[]{0, 255, 0});
        when(colorMath.rgbToHex(any())).thenReturn("#00FF00");

        imageBase64 = solidPngBase64();
    }

    /** Una imagen real: extractAverageColor la decodifica con ImageIO. */
    private static String solidPngBase64() throws IOException {
        BufferedImage img = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(Color.GREEN);
        g.fillRect(0, 0, 20, 20);
        g.dispose();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private void stubScore(double score) {
        when(colorMath.calculateMatchScore(any(int[].class), any(int[].class), any()))
                .thenReturn(BigDecimal.valueOf(score));
    }

    private void stubUploadReturning(String publicId) throws Exception {
        when(uploader.upload(any(), any()))
                .thenReturn(Map.of("secure_url", "https://res.cloudinary.com/" + publicId + ".jpg",
                        "public_id", publicId));
    }

    private GridPhoto existingPhoto(double score, String publicId) {
        GridPhoto existing = new GridPhoto();
        existing.setPlayer(player);
        existing.setRoom(room);
        existing.setSlotIndex(0);
        existing.setScore(BigDecimal.valueOf(score));
        existing.setCloudinaryPublicId(publicId);
        return existing;
    }

    @Test
    @DisplayName("la subida a Cloudinary ocurre ANTES de cualquier escritura en la base")
    void subeAntesDeEscribir() throws Exception {
        stubScore(80);
        stubUploadReturning("nueva");
        when(gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, 0)).thenReturn(Optional.empty());

        RoomService.PhotoSubmission submission =
                roomService.submitPhoto(ROOM_CODE, playerId, 0, imageBase64);

        assertThat(submission.accepted()).isTrue();

        // El corazón del fix: si algún día alguien vuelve a meter el save
        // adentro de la misma transacción que la subida, este orden se rompe.
        var order = inOrder(uploader, gridPhotoRepository);
        order.verify(uploader).upload(any(), any());
        order.verify(gridPhotoRepository).save(any(GridPhoto.class));
    }

    @Test
    @DisplayName("un rebote por conservar-la-mejor no llega a tocar Cloudinary")
    void reboteNoSube() throws Exception {
        stubScore(40);
        room.setKeepBestPhoto(true);
        GridPhoto existing = existingPhoto(90, "vieja");
        when(gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, 0)).thenReturn(Optional.of(existing));

        RoomService.PhotoSubmission submission =
                roomService.submitPhoto(ROOM_CODE, playerId, 0, imageBase64);

        assertThat(submission.accepted()).isFalse();
        assertThat(submission.photo()).isSameAs(existing);
        assertThat(submission.submittedScore()).isEqualByComparingTo(BigDecimal.valueOf(40));

        verify(uploader, never()).upload(any(), any());
        verify(gridPhotoRepository, never()).save(any(GridPhoto.class));
    }

    @Test
    @DisplayName("si falla la subida no se escribe nada en la base")
    void fallaDeSubidaNoEscribe() throws Exception {
        stubScore(80);
        when(gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, 0)).thenReturn(Optional.empty());
        when(uploader.upload(any(), any())).thenThrow(new RuntimeException("cloudinary caido"));

        assertThatThrownBy(() -> roomService.submitPhoto(ROOM_CODE, playerId, 0, imageBase64))
                .isInstanceOf(PhotoUploadFailedException.class);

        // Antes esto lo garantizaba el rollback del @Transactional único.
        // Ahora lo garantiza el orden de las fases, así que vale testearlo.
        verify(gridPhotoRepository, never()).save(any(GridPhoto.class));
    }

    @Test
    @DisplayName("al pisar un casillero se borra de Cloudinary la imagen reemplazada")
    void borraLaReemplazada() throws Exception {
        stubScore(95);
        room.setKeepBestPhoto(true);
        when(gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, 0))
                .thenReturn(Optional.of(existingPhoto(10, "vieja")));
        stubUploadReturning("nueva");

        roomService.submitPhoto(ROOM_CODE, playerId, 0, imageBase64);

        verify(uploader).destroy(eq("vieja"), any());
    }

    @Test
    @DisplayName("si la escritura falla después de subir, la imagen nueva no queda huérfana")
    void limpiaLaImagenSiNoSePudoPersistir() throws Exception {
        stubScore(80);
        when(gridPhotoRepository.findByPlayerIdAndSlotIndex(playerId, 0)).thenReturn(Optional.empty());
        stubUploadReturning("nueva");
        when(gridPhotoRepository.save(any(GridPhoto.class)))
                .thenThrow(new RuntimeException("la base se cayo al guardar"));

        assertThatThrownBy(() -> roomService.submitPhoto(ROOM_CODE, playerId, 0, imageBase64))
                .isInstanceOf(RuntimeException.class);

        verify(uploader).destroy(eq("nueva"), any());
    }
}
