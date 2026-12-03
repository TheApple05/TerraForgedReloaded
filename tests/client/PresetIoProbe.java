package raccoonman.reterraforged.client.gui.screen.presetconfig;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.sun.nio.file.ExtendedOpenOption;

import net.minecraft.util.GsonHelper;
import raccoonman.reterraforged.data.worldgen.preset.settings.Preset;
import raccoonman.reterraforged.data.worldgen.preset.settings.Presets;

public final class PresetIoProbe {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path production = Path.of(args[1]).toRealPath();
        boolean requireCaseInsensitive = Boolean.parseBoolean(args[2]);
        for (Class<?> type : List.of(PresetFile.class, PresetZip.class, Preset.class)) {
            Path origin = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
            check(origin.toRealPath().equals(production), "Expected packaged origin for " + type.getName());
        }
        String minecraft;
        try (var version = GsonHelper.class.getResourceAsStream("/version.json")) {
            if (version == null) throw new AssertionError("Minecraft version metadata is missing");
            minecraft = JsonParser.parseReader(new InputStreamReader(version, StandardCharsets.UTF_8))
                .getAsJsonObject().get("id").getAsString();
        }
        check(minecraft.equals("26.2"), "Minecraft 26.2 classes");
        boolean caseInsensitive = verifyCreation(Files.createDirectory(root.resolve("presets")), requireCaseInsensitive);
        boolean windowsExclusiveLock = verifyZip(Files.createDirectory(root.resolve("exports")));
        System.out.println("PRESET_IO_QA_JSON=" + new Gson().toJson(Map.of(
            "status", "pass",
            "assertions", assertions,
            "java", System.getProperty("java.version"),
            "minecraft", minecraft,
            "caseInsensitiveCreation", caseInsensitive ? "pass" : "skipped: case-sensitive directory",
            "windowsExclusiveZipLock", windowsExclusiveLock ? "pass" : "skipped: Windows only",
            "scope", "Packaged preset creation, edit backup, and ZIP publication on the local filesystem")));
    }

    private static boolean verifyCreation(Path root, boolean requireCaseInsensitive) throws Exception {
        Preset original = Presets.makeLegacyDefault();
        Preset edited = Presets.makeLegacyDefault();
        edited.terrain().general.globalVerticalScale = .75F;
        check(!encode(original).equals(encode(edited)), "Creation contenders produce distinct data");

        Path destination = root.resolve("CustomTerrain.json");
        Path backup = destination.resolveSibling("CustomTerrain.json.bak");
        new PresetFile(destination, original).create();
        check(readPreset(destination).equals(encode(original)), "Unique creation serializes the complete preset");
        check(!Files.exists(backup), "Unique creation does not produce a backup");
        byte[] originalBytes = Files.readAllBytes(destination);
        Files.writeString(backup, "pre-existing backup");
        expect(FileAlreadyExistsException.class, () -> new PresetFile(destination, edited).create(), "Occupied destination");
        check(Arrays.equals(Files.readAllBytes(destination), originalBytes), "Creation preserves the occupied file");
        check(Files.readString(backup).equals("pre-existing backup"), "Creation preserves the occupied file's backup");

        Path caseAlias = root.resolve("customterrain.json");
        boolean caseInsensitive = Files.exists(caseAlias) && Files.isSameFile(destination, caseAlias);
        if (caseInsensitive) {
            expect(FileAlreadyExistsException.class, () -> new PresetFile(caseAlias, edited).create(), "Case alias");
            check(Arrays.equals(Files.readAllBytes(destination), originalBytes), "Case alias leaves original bytes intact");
            check(Files.readString(backup).equals("pre-existing backup"), "Case alias leaves backup intact");
        } else if (requireCaseInsensitive) {
            throw new AssertionError("Required a case-insensitive test directory: " + root);
        }

        Path staleDestination = root.resolve("stale.json");
        check(!Files.exists(staleDestination), "Destination was free when creation was prepared");
        PresetFile staleOperation = new PresetFile(staleDestination, original);
        Files.writeString(staleDestination, "arrived later");
        expect(FileAlreadyExistsException.class, staleOperation::create, "Late-arriving destination");
        check(Files.readString(staleDestination).equals("arrived later"), "Creation preserves the late arrival");

        Path concurrentDestination = root.resolve("concurrent.json");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> createConcurrently(concurrentDestination, original, ready, start));
            var second = executor.submit(() -> createConcurrently(concurrentDestination, edited, ready, start));
            boolean bothReady = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            check(bothReady, "Both concurrent creators reached the starting gate");
            boolean firstWon = first.get(10, TimeUnit.SECONDS);
            boolean secondWon = second.get(10, TimeUnit.SECONDS);
            check(firstWon != secondWon, "Exactly one concurrent creator succeeds");
            check(readPreset(concurrentDestination).equals(encode(firstWon ? original : edited)),
                "The losing creator preserves the winner's complete preset");
        }

        Path failed = root.resolve("failed.json");
        Preset invalid = Presets.makeLegacyDefault();
        invalid.terrain().general.globalVerticalScale = Float.NaN;
        expect(IllegalArgumentException.class, () -> new PresetFile(failed, invalid).create(), "Nonfinite JSON value");
        check(!Files.exists(failed), "Failed creation removes the incomplete file");

        new PresetFile(destination, edited).save();
        check(readPreset(destination).equals(encode(edited)), "Explicit edit replaces the preset with its new contents");
        check(Arrays.equals(Files.readAllBytes(backup), originalBytes), "Edit backup contains the exact previous bytes");
        return caseInsensitive;
    }

    private static boolean createConcurrently(Path destination, Preset preset, CountDownLatch ready,
            CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("Creation gate timed out");
        try {
            new PresetFile(destination, preset).create();
            return true;
        } catch (FileAlreadyExistsException expected) {
            return false;
        }
    }

    private static boolean verifyZip(Path root) throws Exception {
        Path source = Files.createDirectory(root.resolve("source"));
        Path nested = Files.createDirectory(source.resolve("nested"));
        Files.createDirectory(source.resolve("empty"));
        Files.writeString(nested.resolve("preset.json"), "first version");
        Files.writeString(source.resolve("stale.json"), "old entry");
        Path archive = root.resolve("preset.zip");
        PresetZip.write(source, archive);
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            check(readEntry(zip, "nested/preset.json").equals("first version"), "Fresh archive contains nested data");
            check(readEntry(zip, "stale.json").equals("old entry"), "Fresh archive contains its old entry");
            check(zip.getEntry("empty/") != null && zip.getEntry("empty/").isDirectory(),
                "Fresh archive contains the empty directory");
        }

        Files.delete(source.resolve("stale.json"));
        Files.writeString(nested.resolve("preset.json"), "second version");
        PresetZip.write(source, archive);
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            check(readEntry(zip, "nested/preset.json").equals("second version"), "Replacement contains updated data");
            check(zip.getEntry("stale.json") == null, "Replacement drops entries absent from the new source");
        }
        List<Path> before = children(root);
        byte[] previous = Files.readAllBytes(archive);
        expect(IOException.class, () -> PresetZip.write(root.resolve("missing"), archive), "Missing source directory");
        checkArchivePreserved(archive, previous);
        check(children(root).equals(before), "Failed copy removes staging output");

        Path occupiedDirectory = Files.createDirectory(root.resolve("directory.zip"));
        Path marker = Files.writeString(occupiedDirectory.resolve("sentinel"), "keep");
        before = children(root);
        expect(IOException.class, () -> PresetZip.write(source, occupiedDirectory), "Occupied directory at publication path");
        check(Files.readString(marker).equals("keep"), "Failed publication preserves the occupied directory");
        check(children(root).equals(before), "Failed publication removes staging output");

        boolean windows = System.getProperty("os.name").startsWith("Windows");
        if (windows) {
            Files.writeString(nested.resolve("preset.json"), "retry after unlock");
            try (var exclusive = FileChannel.open(archive, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ,
                    ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE)) {
                expect(IOException.class, () -> PresetZip.write(source, archive), "Exclusive Windows destination handle");
                check(exclusive.size() == previous.length, "Locked destination stays intact");
            }
            checkArchivePreserved(archive, previous);
            check(children(root).equals(before), "Locked publication removes staging output");
            PresetZip.write(source, archive);
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                check(readEntry(zip, "nested/preset.json").equals("retry after unlock"),
                    "Publication succeeds on retry after unlocking");
            }
        }
        check(children(root).equals(before), "Successful publication removes staging output");
        return windows;
    }

    private static List<Path> children(Path directory) throws IOException {
        try (var paths = Files.list(directory)) {
            return paths.sorted().toList();
        }
    }

    private static void checkArchivePreserved(Path archive, byte[] previous) throws IOException {
        check(Arrays.equals(Files.readAllBytes(archive), previous), "Failed export preserves exact previous archive bytes");
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            check(readEntry(zip, "nested/preset.json").equals("second version"), "Previous archive remains readable");
        }
    }

    private static String readEntry(ZipFile zip, String name) throws IOException {
        var entry = zip.getEntry(name);
        if (entry == null) throw new AssertionError("Missing ZIP entry: " + name);
        try (var input = zip.getInputStream(entry)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JsonElement readPreset(Path path) throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            var decoded = Preset.DIRECT_CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader)).getOrThrow();
            return encode(decoded);
        }
    }

    private static JsonElement encode(Preset preset) {
        return Preset.DIRECT_CODEC.encodeStart(JsonOps.INSTANCE, preset).getOrThrow();
    }

    private static void expect(Class<? extends Exception> type, CheckedAction action, String scenario) throws Exception {
        try {
            action.run();
        } catch (Exception failure) {
            if (!type.isInstance(failure)) throw failure;
            check(true, scenario + " throws " + type.getSimpleName());
            return;
        }
        throw new AssertionError(scenario + " should throw " + type.getSimpleName());
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
