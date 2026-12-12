package raccoonman.reterraforged.client.gui.screen.presetconfig;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

import org.apache.commons.io.file.PathUtils;

import raccoonman.reterraforged.RTFCommon;

final class PresetZip {
    private PresetZip() {
    }

    static void write(Path input, Path output) throws IOException {
        Path destination = output.toAbsolutePath();
        Path staging = Files.createTempDirectory(destination.getParent(), ".preset-export-");
        Path archive = staging.resolve("datapack.zip");
        Throwable failure = null;
        try {
            try (var zip = FileSystems.newFileSystem(archive, Map.of("create", "true"))) {
                PathUtils.copyDirectory(input, zip.getPath("/"), StandardCopyOption.REPLACE_EXISTING);
            }
            // Keep the previous archive in place until the ZIP filesystem has closed successfully.
            Files.move(archive, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                PathUtils.deleteDirectory(staging);
            } catch (IOException cleanupFailure) {
                if (failure != null) {
                    failure.addSuppressed(cleanupFailure);
                } else {
                    RTFCommon.LOGGER.warn("Unable to clean ZIP staging directory {}", staging, cleanupFailure);
                }
            }
        }
    }
}
