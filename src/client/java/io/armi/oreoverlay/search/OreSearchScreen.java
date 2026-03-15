package io.armi.oreoverlay.search;

import java.util.concurrent.CompletionException;

import org.lwjgl.glfw.GLFW;

import io.armi.oreoverlay.OreOverlayClient;
import io.armi.oreoverlay.data.OreDataException;
import io.armi.oreoverlay.data.OreType;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionLevel;

public final class OreSearchScreen extends Screen {
	private static final Component SEED_PLACEHOLDER = Component.literal("World seed, e.g. -7037735424688343579");

	private final OreOverlayClient overlayClient;

	private SearchState state;
	private EditBox seedField;
	private Button pasteSeedButton;
	private CycleButton<OreType> oreButton;
	private CycleButton<ClusterFilter> filterButton;
	private Button fetchButton;
	private Button resetHiddenButton;
	private Button clearCacheButton;
	private Button reloadButton;
	private Button clearButton;
	private String statusMessage = "Fetch scans fresh 1.21.11 overworld chunks around your current position.";
	private boolean busy;

	public OreSearchScreen(OreOverlayClient overlayClient, SearchState initialState) {
		super(Component.literal("OreOverlay Search"));
		this.overlayClient = overlayClient;
		this.state = initialState == null ? SearchState.defaults() : initialState;
	}

	@Override
	protected void init() {
		int panelWidth = 320;
		int left = (this.width - panelWidth) / 2;
		int top = Math.max(32, this.height / 5);
		int seedFieldWidth = 214;

		this.seedField = this.addRenderableWidget(new EditBox(this.font, left, top + 22, seedFieldWidth, 20, Component.literal("Seed")));
		this.seedField.setMaxLength(64);
		this.seedField.setValue(this.state.seed());
		this.seedField.setResponder(value -> {
			this.state = new SearchState(value, selectedOre(), selectedFilter());
			persistState();
			refreshButtons();
		});
		this.pasteSeedButton = this.addRenderableWidget(
			Button.builder(Component.literal("Paste Seed"), button -> pasteSeed()).bounds(left + seedFieldWidth + 6, top + 22, panelWidth - seedFieldWidth - 6, 20).build()
		);

		this.oreButton = this.addRenderableWidget(
			CycleButton.builder(this::oreLabel, this.state.oreType())
				.withValues(SearchState.searchableOres())
				.create(left, top + 58, 320, 20, Component.literal("Ore"), (button, oreType) -> {
					this.state = new SearchState(this.seedField.getValue(), oreType, selectedFilter());
					persistState();
					refreshButtons();
				})
		);
		this.filterButton = this.addRenderableWidget(
			CycleButton.builder(this::filterLabel, this.state.clusterFilter())
				.withValues(ClusterFilter.ALL, ClusterFilter.MEDIUM, ClusterFilter.BIG)
				.create(left, top + 92, panelWidth, 20, Component.literal("Cluster filter"), (button, clusterFilter) -> {
					this.state = new SearchState(this.seedField.getValue(), selectedOre(), clusterFilter);
					persistState();
					refreshButtons();
				})
		);

		this.fetchButton = this.addRenderableWidget(Button.builder(Component.literal("Fetch"), button -> beginFetch()).bounds(left, top + 132, 102, 20).build());
		this.reloadButton = this.addRenderableWidget(Button.builder(Component.literal("Reload"), button -> reloadOverlayData()).bounds(left + 109, top + 132, 102, 20).build());
		this.clearButton = this.addRenderableWidget(Button.builder(Component.literal("Clear Results"), button -> clearResults()).bounds(left + 218, top + 132, 102, 20).build());
		this.resetHiddenButton = this.addRenderableWidget(Button.builder(Component.literal("Reset Hidden"), button -> resetHiddenMarkers()).bounds(left, top + 158, 157, 20).build());
		this.clearCacheButton = this.addRenderableWidget(Button.builder(Component.literal("Clear Cache"), button -> clearQueryCache()).bounds(left + 163, top + 158, 157, 20).build());

		this.setInitialFocus(this.seedField);
		refreshButtons();
	}

	@Override
	public boolean keyPressed(KeyEvent keyEvent) {
		if (keyEvent.key() == GLFW.GLFW_KEY_ENTER || keyEvent.key() == GLFW.GLFW_KEY_KP_ENTER) {
			if (this.fetchButton != null && this.fetchButton.active) {
				beginFetch();
				return true;
			}
		}

		return super.keyPressed(keyEvent);
	}

	@Override
	public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
		super.render(guiGraphics, mouseX, mouseY, partialTick);

		int panelWidth = 320;
		int left = (this.width - panelWidth) / 2;
		int top = Math.max(32, this.height / 5);
		guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, top - 18, 0xFFFFFF);
		guiGraphics.drawString(this.font, Component.literal("Seed"), left, top + 10, 0xFFFFFF);
		renderSeedPlaceholder(guiGraphics);
		guiGraphics.drawString(this.font, Component.literal("Origin: " + originText()), left, top + 190, 0xC0C0C0);
		guiGraphics.drawString(this.font, Component.literal("Dimension: " + dimensionText()), left, top + 202, 0xC0C0C0);
		guiGraphics.drawString(this.font, Component.literal("Overworld-only in v1. Ancient debris stays JSON-import-only."), left, top + 216, 0xD8A060);
		if (!currentDimension().equals(OreSearchRequest.SUPPORTED_DIMENSION)) {
			guiGraphics.drawString(this.font, Component.literal("Fetch is disabled outside the overworld."), left, top + 228, 0xFF8080);
		}
		if (this.busy) {
			guiGraphics.drawString(this.font, Component.literal("Search running on a background thread..."), left, top + 240, 0xFFF080);
		}
		guiGraphics.drawString(this.font, Component.literal(this.statusMessage), left, top + 254, 0xA8D8FF);
	}

	private void renderSeedPlaceholder(GuiGraphics guiGraphics) {
		if (this.seedField == null || !this.seedField.getValue().isBlank()) {
			return;
		}

		guiGraphics.drawString(this.font, SEED_PLACEHOLDER, this.seedField.getX() + 4, this.seedField.getY() + 6, 0x80909090);
	}

	private void pasteSeed() {
		Long seed = currentWorldSeedIfPermitted();
		if (seed == null) {
			this.statusMessage = "Paste Seed is only available when you are OP in a local world.";
			refreshButtons();
			return;
		}

		this.seedField.setValue(Long.toString(seed));
		this.statusMessage = "Pasted the current world seed into the search box.";
		this.setFocused(this.seedField);
		refreshButtons();
	}

	private void beginFetch() {
		if (this.busy) {
			return;
		}

		if (!currentDimension().equals(OreSearchRequest.SUPPORTED_DIMENSION)) {
			this.statusMessage = "Fetch is disabled outside the overworld in v1.";
			overlayClient.postClientMessage("OreOverlay: fetch is disabled outside the overworld in v1.");
			refreshButtons();
			return;
		}

		this.busy = true;
		this.statusMessage = "Searching around " + originText() + "...";
		persistState();
		refreshButtons();

		SearchState currentState = new SearchState(this.seedField.getValue(), selectedOre(), selectedFilter());
		BlockPos origin = currentOrigin();
		this.overlayClient.searchMarkers(currentState, origin).whenComplete((result, error) -> this.minecraft.execute(() -> {
			this.busy = false;
			if (error != null) {
				Throwable cause = unwrap(error);
				String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
				this.statusMessage = "Search failed: " + message;
				this.overlayClient.postClientMessage("OreOverlay: search failed: " + message);
			} else {
				this.overlayClient.applySearchResult(result, true);
				this.statusMessage = "Loaded " + result.markerCount() + " markers via local exact search" + (result.fromCache() ? " cache." : ".");
			}
			refreshButtons();
		}));
	}

	private void reloadOverlayData() {
		this.overlayClient.reloadOreData(true);
		this.statusMessage = "Reloaded the current ores.json snapshot.";
		refreshButtons();
	}

	private void clearResults() {
		try {
			this.overlayClient.clearSearchResults(currentState());
			this.statusMessage = "Cleared the current overlay results.";
		} catch (OreDataException exception) {
			this.statusMessage = "Failed to clear results: " + exception.getMessage();
			this.overlayClient.postClientMessage("OreOverlay: clear failed: " + exception.getMessage());
		}
		refreshButtons();
	}

	private void resetHiddenMarkers() {
		try {
			int restoredMarkers = this.overlayClient.resetHiddenMarkers();
			this.statusMessage = restoredMarkers == 0
				? "No hidden markers were stored for the current dataset."
				: "Restored " + restoredMarkers + " hidden markers for the current dataset.";
		} catch (OreDataException exception) {
			this.statusMessage = "Failed to reset hidden markers: " + exception.getMessage();
			this.overlayClient.postClientMessage("OreOverlay: failed to reset hidden markers: " + exception.getMessage());
		}
		refreshButtons();
	}

	private void clearQueryCache() {
		try {
			int clearedEntries = this.overlayClient.clearQueryCache();
			this.statusMessage = clearedEntries == 0
				? "Query cache was already empty."
				: "Cleared " + clearedEntries + " cached query " + (clearedEntries == 1 ? "entry." : "entries.");
		} catch (OreSearchException exception) {
			this.statusMessage = "Failed to clear query cache: " + exception.getMessage();
			this.overlayClient.postClientMessage("OreOverlay: failed to clear query cache: " + exception.getMessage());
		}
		refreshButtons();
	}

	private SearchState currentState() {
		return new SearchState(this.seedField == null ? this.state.seed() : this.seedField.getValue(), selectedOre(), selectedFilter());
	}

	private void persistState() {
		this.overlayClient.saveSearchState(currentState());
	}

	private void refreshButtons() {
		if (this.fetchButton == null) {
			return;
		}

		boolean hasWorld = this.minecraft != null && this.minecraft.player != null && this.minecraft.level != null;
		boolean correctDimension = OreSearchRequest.SUPPORTED_DIMENSION.equals(currentDimension());
		boolean hasSeed = this.seedField != null && !this.seedField.getValue().isBlank();
		boolean canPasteSeed = currentWorldSeedIfPermitted() != null;
		boolean hasHiddenMarkers = this.overlayClient.hiddenMarkerCount() > 0;
		this.fetchButton.active = !this.busy && hasWorld && correctDimension && hasSeed;
		this.pasteSeedButton.active = !this.busy && canPasteSeed;
		this.resetHiddenButton.active = !this.busy && hasHiddenMarkers;
		this.clearCacheButton.active = !this.busy;
		this.reloadButton.active = !this.busy;
		this.clearButton.active = !this.busy;
	}

	private Long currentWorldSeedIfPermitted() {
		if (this.minecraft == null || this.minecraft.player == null || this.minecraft.getSingleplayerServer() == null) {
			return null;
		}

		if (!this.minecraft.getSingleplayerServer().getProfilePermissions(this.minecraft.player.nameAndId()).level().isEqualOrHigherThan(PermissionLevel.GAMEMASTERS)) {
			return null;
		}

		return this.minecraft.getSingleplayerServer().overworld().getSeed();
	}

	private BlockPos currentOrigin() {
		if (this.minecraft == null || this.minecraft.player == null) {
			return BlockPos.ZERO;
		}

		return BlockPos.containing(this.minecraft.player.position());
	}

	private String originText() {
		if (this.minecraft == null || this.minecraft.player == null) {
			return "No active player";
		}

		BlockPos origin = currentOrigin();
		return origin.getX() + " / " + origin.getY() + " / " + origin.getZ();
	}

	private String dimensionText() {
		String dimension = currentDimension();
		return dimension.isBlank() ? "No active world" : dimension;
	}

	private String currentDimension() {
		if (this.minecraft == null || this.minecraft.level == null) {
			return "";
		}

		return this.minecraft.level.dimension().identifier().toString();
	}

	private OreType selectedOre() {
		return this.oreButton == null ? SearchState.sanitizeOre(this.state.oreType()) : this.oreButton.getValue();
	}

	private ClusterFilter selectedFilter() {
		return this.filterButton == null ? this.state.clusterFilter() : this.filterButton.getValue();
	}

	private Component oreLabel(OreType oreType) {
		return Component.literal(switch (oreType) {
			case DIAMOND -> "Diamond";
			case REDSTONE -> "Redstone";
			case GOLD -> "Gold";
			case IRON -> "Iron";
			case EMERALD -> "Emerald";
			case LAPIS -> "Lapis Lazuli";
			case COAL -> "Coal";
			case COPPER -> "Copper";
			default -> oreType.id();
		});
	}

	private Component filterLabel(ClusterFilter filter) {
		return Component.literal(switch (filter) {
			case ALL -> "All clusters";
			case MEDIUM -> "Medium+";
			case BIG -> "Big only";
		});
	}

	private Throwable unwrap(Throwable throwable) {
		if (throwable instanceof CompletionException completionException && completionException.getCause() != null) {
			return completionException.getCause();
		}

		return throwable;
	}
}
