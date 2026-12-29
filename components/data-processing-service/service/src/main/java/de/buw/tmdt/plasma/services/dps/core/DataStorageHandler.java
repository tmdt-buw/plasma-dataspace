package de.buw.tmdt.plasma.services.dps.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.buw.tmdt.plasma.converter.csv.CSVConverter;
import de.buw.tmdt.plasma.converter.esri.ESRIConverter;
import de.buw.tmdt.plasma.converter.geojson.GeoJSONConverter;
import de.buw.tmdt.plasma.services.dps.api.SampleDTO;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@SuppressFBWarnings({"PATH_TRAVERSAL_IN", "NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE"})
public class DataStorageHandler {

    @Value("${plasma.dps.storage.directory:./storage}")
    String storageDirectoryString;

    ObjectMapper objectMapper = new ObjectMapper();

    private static final Logger log = LoggerFactory.getLogger(DataStorageHandler.class);

    // A client-supplied ID names exactly one direct child of the storage directory.
    // No dots or separators: "..", absolute paths and hidden staging files are impossible.
    private static final Pattern DATA_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

    Path dataFolder(String dataId) {
        if (dataId == null || !DATA_ID.matcher(dataId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid dataId");
        }
        Path root = Paths.get(storageDirectoryString).toAbsolutePath().normalize();
        Path folder = root.resolve(dataId).normalize();
        if (!root.equals(folder.getParent())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid dataId");
        }
        return folder;
    }

    @PostConstruct
    public void initStorage() {
        log.info("Storage directory: {}", storageDirectoryString);
        File validationPath = new File(storageDirectoryString);
        if (!validationPath.exists()) {
            if (!validationPath.mkdirs()) {
                throw new RuntimeException("Could not init folder for data");
            }
        }
    }

    /**
     * Processes a file and returns the converted data.
     *
     * @param dataId data id, can be null
     * @param file   file to process
     * @return sample dto consisting of data id and sample
     */
    public SampleDTO storeFile(@Nullable String dataId, @NotNull MultipartFile file) {

        return processFile(dataId, file, true);
    }

    public SampleDTO previewFile(@Nullable String dataId, @NotNull MultipartFile file) {
        return processFile(dataId, file, false);
    }

    private SampleDTO processFile(@Nullable String dataId, @NotNull MultipartFile file, boolean persist) {
        // Generate data id if not provided
        if (dataId == null) {
            dataId = UUID.randomUUID().toString();
        }
        Path folderPath = dataFolder(dataId);

        String fileEnding = StringUtils.substringAfterLast(file.getOriginalFilename(), ".");
        String result = "";


        try {
            String content = new String(file.getBytes(), StandardCharsets.UTF_8);
            if ("geojson".equals(fileEnding)) {
                result = GeoJSONConverter.convert(content);
            } else if ("zip".equalsIgnoreCase(fileEnding)) {
                // Convert ESRI to JSON
                byte[] bytes = file.getBytes();
                // Create temp file
                Path archive = Files.createTempFile("plasma-source-", ".zip");
                try {
                    Files.write(archive, bytes);
                    result = GeoJSONConverter.convert(ESRIConverter.convertToGeoJSON(archive));
                } finally {
                    Files.deleteIfExists(archive);
                }
            } else if ("csv".equalsIgnoreCase(fileEnding)) {
                // Convert CSV to JSON
                result = CSVConverter.convert(content, 1);
            } else if ("json".equalsIgnoreCase(fileEnding)) {
                result = content;
            }
        } catch (IOException | de.buw.tmdt.plasma.converter.ConversionException e) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "Could not convert file"
            );
        }

        List<String> jsonSampleList = new ArrayList<>();
        try {
            JsonNode obj = objectMapper.readTree(result);
            if (obj == null || obj.isMissingNode()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty or unsupported data file");
            }
            if (obj.isArray()) {
                int counter = 0;

                for (JsonNode element : obj) {
                    counter++;
                    jsonSampleList.add(element.toString());
                    if (counter >= 10) {
                        break;
                    }
                }
            } else {
                jsonSampleList.add(obj.toString());
            }
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "Formatting error in JSON file"
            );
        }

        // Preview requests never create a dataset directory or a persistent source file.
        if (!persist) return new SampleDTO(dataId, "", jsonSampleList);
        try {
            Path folder = Files.createDirectories(folderPath);
            String dateString = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").format(ZonedDateTime.now());
            Path stored = publishVersion(folder, dateString, result);
            return new SampleDTO(dataId, stored.getFileName().toString(), jsonSampleList);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not store file", e);
        }
    }

    private Path publishVersion(Path folder, String date, String json) throws IOException {
        // Stage on the storage filesystem, outside the dataset's public listing.
        Path pending = Files.createTempFile(Paths.get(storageDirectoryString), ".pending-", ".json");
        try {
            Files.write(pending, json.getBytes(StandardCharsets.UTF_8));
            long sequence;
            try (java.util.stream.Stream<Path> files = Files.list(folder)) {
                sequence = files.count() + 1;
            }
            while (true) {
                Path target = folder.resolve(date + "_upload_" + sequence + ".json");
                try {
                    // Atomic publication of complete bytes; existing files are never replaced.
                    return Files.createLink(target, pending);
                } catch (FileAlreadyExistsException collision) {
                    sequence++;
                }
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /**
     * Get all files for a given dataId.
     *
     * @param dataId data id to fetch data for
     * @return sorted list of files
     */
    public List<File> listFiles(String dataId) {
        File folder = dataFolder(dataId).toFile();
        List<File> fileList = new ArrayList<>();
        if (folder.exists()) {
            Collections.addAll(fileList, Objects.requireNonNull(folder.listFiles()));
        }
        return fileList.stream().sorted().collect(Collectors.toList());
    }

}
