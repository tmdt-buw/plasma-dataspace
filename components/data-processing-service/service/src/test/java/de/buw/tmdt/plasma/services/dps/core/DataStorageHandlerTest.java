package de.buw.tmdt.plasma.services.dps.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.buw.tmdt.plasma.services.dps.api.SampleDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DataStorageHandlerTest {
    @TempDir
    Path directory;
    private DataStorageHandler storageHandler;

    @BeforeEach
    void setup() {
        storageHandler = new DataStorageHandler();
        storageHandler.storageDirectoryString = directory.toString();
        storageHandler.initStorage();
    }

    @Test
    void cancelledPreviewDoesNotLeaveAFileOrDirectory() {
        var file = new MockMultipartFile("file", "source.json", "application/json", "[1,2]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("1", "2"), storageHandler.previewFile("pending", file).getSamples());
        assertFalse(Files.exists(directory.resolve("pending")));
        storageHandler.storeFile("pending", file);
        storageHandler.previewFile("pending", file);
        assertEquals(1, storageHandler.listFiles("pending").size());
    }

    @Test
    void concurrentUploadsRetainTheirOwnBytes() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        var start = new java.util.concurrent.CountDownLatch(1);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<SampleDTO>>();
        try {
            for (int i = 0; i < 32; i++) {
                byte[] json = ("[" + i + "]").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                futures.add(pool.submit(() -> {
                    start.await();
                    return storageHandler.storeFile("same-model",
                            new MockMultipartFile("input", "input.json", "application/json", json));
                }));
            }
            start.countDown();
            for (int i = 0; i < futures.size(); i++) {
                SampleDTO result = futures.get(i).get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("[" + i + "]", Files.readString(directory.resolve("same-model").resolve(result.getFilename())));
            }
            assertEquals(32, storageHandler.listFiles("same-model").size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void clientDataIdsCannotLeaveTheStorageDirectory() {
        var file = new MockMultipartFile("file", "source.json", "application/json", "[1]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (String dataId : List.of("../outside", "..", ".", "a/../../x", "/tmp/x", "a\\b", ".pending-x", "", "x".repeat(129))) {
            var stored = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> storageHandler.storeFile(dataId, file), dataId);
            assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, stored.getStatusCode(), dataId);
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> storageHandler.listFiles(dataId), dataId);
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> storageHandler.previewFile(dataId, file), dataId);
        }
        assertFalse(Files.exists(directory.getParent().resolve("outside")));
        String uuid = java.util.UUID.randomUUID().toString();
        storageHandler.storeFile(uuid, file);
        assertEquals(1, storageHandler.listFiles(uuid).size());
    }

    private MockMultipartFile flightFile() throws IOException {
        try (InputStream input = getClass().getResourceAsStream("/flight.json")) {
            assertNotNull(input);
            return new MockMultipartFile("flight.json", "flight.json", "application/json", input);
        }
    }

    @Test
    void uploadPreservesJsonContent() throws IOException {
        MockMultipartFile file = flightFile();
        SampleDTO sample = storageHandler.storeFile(null, file);
        assertNotNull(sample.getDataId());
        List<File> files = storageHandler.listFiles(sample.getDataId());
        assertEquals(1, files.size());
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.readTree(file.getBytes()), mapper.readTree(files.get(0)));
    }

    @Test
    void subsequentUploadPreservesPreviousVersion() throws IOException {
        MockMultipartFile file = flightFile();
        SampleDTO first = storageHandler.storeFile(null, file);
        File original = storageHandler.listFiles(first.getDataId()).get(0);
        byte[] originalBytes = Files.readAllBytes(original.toPath());
        SampleDTO second = storageHandler.storeFile(first.getDataId(), file);
        assertEquals(first.getDataId(), second.getDataId());
        List<File> files = storageHandler.listFiles(first.getDataId());
        assertEquals(2, files.size());
        assertTrue(files.contains(original));
        assertArrayEquals(originalBytes, Files.readAllBytes(original.toPath()));
    }
}
