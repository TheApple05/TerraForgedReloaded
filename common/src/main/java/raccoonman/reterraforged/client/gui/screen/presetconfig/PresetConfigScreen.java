package raccoonman.reterraforged.client.gui.screen.presetconfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.commons.io.file.PathUtils;

import com.mojang.datafixers.util.Pair;

import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.core.RegistryAccess;
import net.minecraft.data.DataGenerator;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.world.level.levelgen.WorldOptions;
import raccoonman.reterraforged.RTFCommon;
import raccoonman.reterraforged.client.gui.screen.page.LinkedPageScreen;
import raccoonman.reterraforged.client.gui.screen.presetconfig.PresetListPage.PresetEntry;
import raccoonman.reterraforged.data.worldgen.Datapacks;
import raccoonman.reterraforged.data.worldgen.preset.settings.Preset;
import raccoonman.reterraforged.mixin.CreateWorldScreenInvoker;

/** Edits a preset and delegates datapack validation to the parent world screen. */
public class PresetConfigScreen extends LinkedPageScreen {
	private CreateWorldScreen parent;
	
	public PresetConfigScreen(CreateWorldScreen parent) {
		this.parent = parent;
		this.currentPage = new PresetListPage(this);
	}
	
	@Override
	public void onClose() {
		super.onClose();

		// Applying a preset hands control to vanilla's asynchronous validation
		// screen. Keep that screen (and any error/confirmation) until it returns.
		if (this.minecraft.gui.screen() == this) {
			this.minecraft.gui.setScreen(this.parent);
		}
	}
	
	public void setSeed(long seed) {
		//TODO update the seed edit box
		this.parent.getUiState().setSettings(this.getSettings().withOptions((options) -> {
			return new WorldOptions(seed, options.generateStructures(), options.generateBonusChest());
		}));
	}
	
	public WorldCreationContext getSettings() {
		return this.parent.getUiState().getSettings();
	}

	public void applyPreset(PresetEntry preset) throws IOException {		
		CreateWorldScreenInvoker parentAccess = (CreateWorldScreenInvoker) this.parent;
		Pair<Path, PackRepository> path = parentAccess.reterraforged$getDataPackSelectionSettings(this.parent.getUiState().getSettings().dataConfiguration());
		Path exportPath = path.getFirst().resolve("reterraforged-preset.zip");
		this.exportAsDatapack(exportPath, preset);
		PackRepository repository = path.getSecond();
		repository.reload();
		if(repository.addPack("file/" + exportPath.getFileName())) {
			parentAccess.reterraforged$tryApplyNewDataPacks(repository, false, (data) -> {
			});
		}
	}
	
	public void exportAsDatapack(Path outputPath, PresetEntry presetEntry) throws IOException {
		Path datagenPath = Files.createTempDirectory("datagen-target-");
		Throwable failure = null;
		try {
			Path datagenOutputPath = datagenPath.resolve("output");
			RegistryAccess registryAccess = this.getSettings().worldgenLoadContext();
			Preset preset = presetEntry.getPreset();
			Component presetName = presetEntry.getName();
			DataGenerator dataGenerator = Datapacks.makePreset(preset, registryAccess, datagenPath, datagenOutputPath, presetName.getString());
			dataGenerator.run();
			PresetZip.write(datagenOutputPath, outputPath);
		} catch (IOException | RuntimeException | Error e) {
			failure = e;
			throw e;
		} finally {
			try {
				PathUtils.deleteDirectory(datagenPath);
			} catch (IOException cleanupFailure) {
				if (failure != null) {
					failure.addSuppressed(cleanupFailure);
				} else {
					RTFCommon.LOGGER.warn("Unable to clean datapack staging directory {}", datagenPath, cleanupFailure);
				}
			}
		}
		RTFCommon.LOGGER.info("Exported datapack to {}", outputPath);
	}
}
