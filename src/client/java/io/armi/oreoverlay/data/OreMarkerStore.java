package io.armi.oreoverlay.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

public final class OreMarkerStore {
	public static final int DEFAULT_MAX_RENDER_DISTANCE = 160;

	private final String dimension;
	private final int maxRenderDistance;
	private final double maxRenderDistanceSqr;
	private final Map<ChunkPos, List<OreMarker>> markersByChunk;
	private final int markerCount;

	private OreMarkerStore(String dimension, int maxRenderDistance, Map<ChunkPos, List<OreMarker>> markersByChunk, int markerCount) {
		this.dimension = dimension;
		this.maxRenderDistance = maxRenderDistance;
		this.maxRenderDistanceSqr = (double) maxRenderDistance * (double) maxRenderDistance;
		this.markersByChunk = markersByChunk;
		this.markerCount = markerCount;
	}

	public static OreMarkerStore empty() {
		return new OreMarkerStore("", DEFAULT_MAX_RENDER_DISTANCE, Map.of(), 0);
	}

	public static OreMarkerStore fromDataset(OreDataset dataset) {
		if (dataset.ores().isEmpty() || dataset.dimension().isBlank()) {
			return empty();
		}

		Map<ChunkPos, List<OreMarker>> mutableBuckets = new LinkedHashMap<>();
		for (OreMarker marker : dataset.ores()) {
			ChunkPos chunkPos = new ChunkPos(marker.chunkX(), marker.chunkZ());
			mutableBuckets.computeIfAbsent(chunkPos, ignored -> new ArrayList<>()).add(marker);
		}

		Map<ChunkPos, List<OreMarker>> buckets = new LinkedHashMap<>();
		for (Map.Entry<ChunkPos, List<OreMarker>> entry : mutableBuckets.entrySet()) {
			buckets.put(entry.getKey(), List.copyOf(entry.getValue()));
		}

		return new OreMarkerStore(dataset.dimension(), DEFAULT_MAX_RENDER_DISTANCE, Map.copyOf(buckets), dataset.markerCount());
	}

	public int markerCount() {
		return markerCount;
	}

	public int maxRenderDistance() {
		return maxRenderDistance;
	}

	public boolean hasMarkerAt(String currentDimension, BlockPos pos) {
		if (markerCount == 0 || !dimension.equals(currentDimension)) {
			return false;
		}

		List<OreMarker> bucket = markersByChunk.get(new ChunkPos(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16)));
		if (bucket == null) {
			return false;
		}

		for (OreMarker marker : bucket) {
			if (marker.x() == pos.getX() && marker.y() == pos.getY() && marker.z() == pos.getZ()) {
				return true;
			}
		}

		return false;
	}

	public List<OreMarker> getVisibleMarkers(String currentDimension, Vec3 position) {
		if (markerCount == 0 || !dimension.equals(currentDimension)) {
			return List.of();
		}

		int minBlockX = (int) Math.floor(position.x) - maxRenderDistance;
		int maxBlockX = (int) Math.floor(position.x) + maxRenderDistance;
		int minBlockZ = (int) Math.floor(position.z) - maxRenderDistance;
		int maxBlockZ = (int) Math.floor(position.z) + maxRenderDistance;
		int minChunkX = Math.floorDiv(minBlockX, 16);
		int maxChunkX = Math.floorDiv(maxBlockX, 16);
		int minChunkZ = Math.floorDiv(minBlockZ, 16);
		int maxChunkZ = Math.floorDiv(maxBlockZ, 16);

		List<OreMarker> visibleMarkers = new ArrayList<>();
		for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
			for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
				List<OreMarker> bucket = markersByChunk.get(new ChunkPos(chunkX, chunkZ));
				if (bucket == null) {
					continue;
				}

				for (OreMarker marker : bucket) {
					// Use horizontal distance so ores stay visible when the player is far above or below them.
					if (marker.horizontalDistanceToSqr(position.x, position.z) <= maxRenderDistanceSqr) {
						visibleMarkers.add(marker);
					}
				}
			}
		}

		return visibleMarkers;
	}
}
