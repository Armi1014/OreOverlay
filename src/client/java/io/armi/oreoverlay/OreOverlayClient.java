package io.armi.oreoverlay;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.Deque;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryUtil;

import io.armi.oreoverlay.data.OreDataException;
import io.armi.oreoverlay.data.OreDataLoader;
import io.armi.oreoverlay.data.OreDataset;
import io.armi.oreoverlay.data.HiddenMarkerStateStore;
import io.armi.oreoverlay.data.OreMarker;
import io.armi.oreoverlay.data.OreMarkerStore;
import io.armi.oreoverlay.search.OreSearchScreen;
import io.armi.oreoverlay.search.OreSearchException;
import io.armi.oreoverlay.search.OreSearchService;
import io.armi.oreoverlay.search.SearchExecutionResult;
import io.armi.oreoverlay.search.SearchState;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public class OreOverlayClient implements ClientModInitializer {
	private static final RenderPipeline FILLED_THROUGH_WALLS = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(OreOverlay.MOD_ID, "pipeline/debug_filled_box_through_walls"))
			.withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
			.build()
	);

	private static final ByteBufferBuilder ALLOCATOR = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE);
	private static final Vector4f COLOR_MODULATOR = new Vector4f(1f, 1f, 1f, 1f);
	private static final Vector3f MODEL_OFFSET = new Vector3f();
	private static final Matrix4f TEXTURE_MATRIX = new Matrix4f();
	private static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.GAMEPLAY;

	private final OreDataLoader dataLoader = new OreDataLoader();
	private final HiddenMarkerStateStore hiddenMarkerStateStore = new HiddenMarkerStateStore();
	private final OreSearchService searchService = new OreSearchService();
	private final Deque<String> pendingMessages = new ArrayDeque<>();

	private BufferBuilder buffer;
	private MappableRingBuffer vertexBuffer;
	private OreDataset currentDataset = OreDataset.empty();
	private OreMarkerStore markerStore = OreMarkerStore.empty();
	private KeyMapping toggleOverlayKey;
	private KeyMapping reloadDataKey;
	private KeyMapping openSearchKey;
	private boolean overlayEnabled = true;

	@Override
	public void onInitializeClient() {
		registerKeyBindings();
		WorldRenderEvents.BEFORE_TRANSLUCENT.register(this::extractAndDrawBox);
		ClientTickEvents.END_CLIENT_TICK.register(this::handleClientTick);
		ClientPlayerBlockBreakEvents.AFTER.register(this::handleClientBlockBreak);
		reloadOreData(false);
		OreOverlay.LOGGER.info("OreOverlay client initialized");
	}

	private void registerKeyBindings() {
		toggleOverlayKey = KeyBindingHelper.registerKeyBinding(
			new KeyMapping("key.oreoverlay.toggle_overlay", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_O, KEY_CATEGORY)
		);
		reloadDataKey = KeyBindingHelper.registerKeyBinding(
			new KeyMapping("key.oreoverlay.reload_data", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_R, KEY_CATEGORY)
		);
		openSearchKey = KeyBindingHelper.registerKeyBinding(
			new KeyMapping("key.oreoverlay.open_search", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, KEY_CATEGORY)
		);
	}

	private void handleClientTick(Minecraft client) {
		flushPendingMessages(client);

		while (toggleOverlayKey.consumeClick()) {
			overlayEnabled = !overlayEnabled;
			showClientMessage("OreOverlay: overlay " + (overlayEnabled ? "enabled." : "disabled."));
		}

		while (reloadDataKey.consumeClick()) {
			reloadOreData(true);
		}

		while (openSearchKey.consumeClick()) {
			if (client.screen == null) {
				client.setScreen(new OreSearchScreen(this, loadSearchState()));
			}
		}
	}

	private void handleClientBlockBreak(ClientLevel world, LocalPlayer player, net.minecraft.core.BlockPos pos, BlockState state) {
		removeMarkersAt(world.dimension().identifier().toString(), pos);
	}

	private void extractAndDrawBox(WorldRenderContext context) {
		renderBox(context);
		if (buffer != null) {
			drawFilledThroughWalls(Minecraft.getInstance(), FILLED_THROUGH_WALLS);
		}
	}

	private void renderBox(WorldRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		if (!overlayEnabled || mc.player == null || mc.level == null) {
			return;
		}

		Vec3 camera = context.worldState().cameraRenderState.pos;
		List<OreMarker> visibleMarkers = markerStore.getVisibleMarkers(mc.level.dimension().identifier().toString(), camera);
		if (visibleMarkers.isEmpty()) {
			return;
		}

		PoseStack matrices = context.matrices();
		matrices.pushPose();
		matrices.translate(-camera.x, -camera.y, -camera.z);

		if (buffer == null) {
			buffer = new BufferBuilder(
				ALLOCATOR,
				FILLED_THROUGH_WALLS.getVertexFormatMode(),
				FILLED_THROUGH_WALLS.getVertexFormat()
			);
		}

		Matrix4fc pose = matrices.last().pose();
		for (OreMarker marker : visibleMarkers) {
			renderFilledBox(
				pose,
				buffer,
				marker.x(), marker.y(), marker.z(),
				marker.x() + 1.0f, marker.y() + 1.0f, marker.z() + 1.0f,
				marker.type().red(), marker.type().green(), marker.type().blue(), marker.type().alpha()
			);
		}

		matrices.popPose();
	}

	public void reloadOreData(boolean announceToPlayer) {
		try {
			OreDataset dataset = dataLoader.load();
			applyDataset(dataset);

			if (announceToPlayer) {
				if (dataLoader.dataFileExists()) {
					showClientMessage("OreOverlay: loaded " + markerStore.markerCount() + " markers from " + dataLoader.getConfigPath() + ".");
				} else {
					showClientMessage("OreOverlay: no ore data file found at " + dataLoader.getConfigPath() + ". Rendering 0 markers.");
				}
			}

			OreOverlay.LOGGER.info("Loaded {} ore markers from {}", markerStore.markerCount(), dataLoader.getConfigPath());
		} catch (OreDataException exception) {
			showClientMessage("OreOverlay: reload failed: " + exception.getMessage());
			OreOverlay.LOGGER.warn("Failed to reload ore marker data", exception);
		}
	}

	private void showClientMessage(String message) {
		Minecraft client = Minecraft.getInstance();
		if (client.player != null) {
			client.player.displayClientMessage(Component.literal(message), false);
			return;
		}

		pendingMessages.addLast(message);
	}

	private void flushPendingMessages(Minecraft client) {
		if (client.player == null) {
			return;
		}

		while (!pendingMessages.isEmpty()) {
			client.player.displayClientMessage(Component.literal(pendingMessages.removeFirst()), false);
		}
	}

	public SearchState loadSearchState() {
		return searchService.loadState();
	}

	public void saveSearchState(SearchState state) {
		searchService.saveState(state);
	}

	public CompletableFuture<SearchExecutionResult> searchMarkers(SearchState state, net.minecraft.core.BlockPos origin) {
		return searchService.search(state, origin);
	}

	public SearchExecutionResult clearSearchResults(SearchState state) throws OreDataException {
		SearchExecutionResult result = searchService.clearResults(state);
		applyDataset(result.dataset());
		showClientMessage("OreOverlay: cleared overlay results.");
		return result;
	}

	public int resetHiddenMarkers() throws OreDataException {
		int restoredMarkers = hiddenMarkerStateStore.reset(currentDataset);
		applyDataset(currentDataset);
		return restoredMarkers;
	}

	public int hiddenMarkerCount() {
		return Math.max(0, currentDataset.markerCount() - markerStore.markerCount());
	}

	public int clearQueryCache() throws OreSearchException {
		return searchService.clearQueryCache();
	}

	public void applySearchResult(SearchExecutionResult result, boolean announceToPlayer) {
		applyDataset(result.dataset());
		if (announceToPlayer) {
			String cacheSuffix = result.fromCache() ? " (cache)" : "";
			showClientMessage("OreOverlay: loaded " + result.markerCount() + " markers via local exact search" + cacheSuffix + ".");
		}
	}

	public void postClientMessage(String message) {
		showClientMessage(message);
	}

	private void applyDataset(OreDataset dataset) {
		currentDataset = dataset;
		markerStore = OreMarkerStore.fromDataset(hiddenMarkerStateStore.apply(dataset));
	}

	private void removeMarkersAt(String currentDimension, net.minecraft.core.BlockPos pos) {
		if (!currentDimension.equals(currentDataset.dimension()) || currentDataset.ores().isEmpty()) {
			return;
		}

		for (OreMarker marker : currentDataset.ores()) {
			if (marker.x() == pos.getX() && marker.y() == pos.getY() && marker.z() == pos.getZ()) {
				try {
					hiddenMarkerStateStore.hide(currentDataset, pos);
					applyDataset(currentDataset);
				} catch (OreDataException exception) {
					OreOverlay.LOGGER.warn("Failed to persist hidden ore marker at {}", pos, exception);
				}
				return;
			}
		}
	}

	private void renderFilledBox(
		Matrix4fc positionMatrix,
		BufferBuilder buffer,
		float minX, float minY, float minZ,
		float maxX, float maxY, float maxZ,
		float red, float green, float blue, float alpha
	) {
		buffer.addVertex(positionMatrix, minX, minY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, minY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, maxY, maxZ).setColor(red, green, blue, alpha);

		buffer.addVertex(positionMatrix, maxX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, maxY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, minZ).setColor(red, green, blue, alpha);

		buffer.addVertex(positionMatrix, minX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, minY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, maxY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, maxY, minZ).setColor(red, green, blue, alpha);

		buffer.addVertex(positionMatrix, maxX, minY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, maxZ).setColor(red, green, blue, alpha);

		buffer.addVertex(positionMatrix, minX, maxY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, maxY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, maxY, minZ).setColor(red, green, blue, alpha);

		buffer.addVertex(positionMatrix, minX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, minY, minZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, maxX, minY, maxZ).setColor(red, green, blue, alpha);
		buffer.addVertex(positionMatrix, minX, minY, maxZ).setColor(red, green, blue, alpha);
	}

	private void drawFilledThroughWalls(Minecraft client, RenderPipeline pipeline) {
		MeshData builtBuffer = buffer.buildOrThrow();
		MeshData.DrawState drawParameters = builtBuffer.drawState();
		VertexFormat format = drawParameters.format();

		GpuBuffer vertices = upload(drawParameters, format, builtBuffer);
		draw(client, pipeline, builtBuffer, drawParameters, vertices, format);

		vertexBuffer.rotate();
		buffer = null;
	}

	private GpuBuffer upload(MeshData.DrawState drawParameters, VertexFormat format, MeshData builtBuffer) {
		int vertexBufferSize = drawParameters.vertexCount() * format.getVertexSize();

		if (vertexBuffer == null || vertexBuffer.size() < vertexBufferSize) {
			if (vertexBuffer != null) {
				vertexBuffer.close();
			}

			vertexBuffer = new MappableRingBuffer(
				() -> OreOverlay.MOD_ID + " box vertex buffer",
				GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE,
				vertexBufferSize
			);
		}

		CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
		GpuBuffer.MappedView mappedView = commandEncoder.mapBuffer(vertexBuffer.currentBuffer().slice(), false, true);
		MemoryUtil.memCopy(builtBuffer.vertexBuffer(), mappedView.data());
		mappedView.close();

		return vertexBuffer.currentBuffer();
	}

	private void draw(
		Minecraft client,
		RenderPipeline pipeline,
		MeshData builtBuffer,
		MeshData.DrawState drawParameters,
		GpuBuffer vertices,
		VertexFormat format
	) {
		GpuBuffer indices;
		VertexFormat.IndexType indexType;

		if (pipeline.getVertexFormatMode() == VertexFormat.Mode.QUADS) {
			builtBuffer.sortQuads(ALLOCATOR, RenderSystem.getProjectionType().vertexSorting());
			indices = pipeline.getVertexFormat().uploadImmediateIndexBuffer(builtBuffer.indexBuffer());
			indexType = builtBuffer.drawState().indexType();
		} else {
			RenderSystem.AutoStorageIndexBuffer shapeIndexBuffer =
				RenderSystem.getSequentialBuffer(pipeline.getVertexFormatMode());
			indices = shapeIndexBuffer.getBuffer(drawParameters.indexCount());
			indexType = shapeIndexBuffer.type();
		}

		GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
			.writeTransform(RenderSystem.getModelViewMatrix(), COLOR_MODULATOR, MODEL_OFFSET, TEXTURE_MATRIX);

		try (RenderPass renderPass = RenderSystem.getDevice()
			.createCommandEncoder()
			.createRenderPass(
				() -> OreOverlay.MOD_ID + " box render pass",
				client.getMainRenderTarget().getColorTextureView(),
				OptionalInt.empty(),
				client.getMainRenderTarget().getDepthTextureView(),
				OptionalDouble.empty()
			)) {
			renderPass.setPipeline(pipeline);
			RenderSystem.bindDefaultUniforms(renderPass);
			renderPass.setUniform("DynamicTransforms", dynamicTransforms);
			renderPass.setVertexBuffer(0, vertices);
			renderPass.setIndexBuffer(indices, indexType);
			renderPass.drawIndexed(0, 0, drawParameters.indexCount(), 1);
		}

		builtBuffer.close();
	}
}
