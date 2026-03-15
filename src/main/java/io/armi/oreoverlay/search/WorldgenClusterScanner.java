package io.armi.oreoverlay.search;

import java.io.IOException;
import java.net.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.yggdrasil.ServicesKeySet;
import com.mojang.serialization.Lifecycle;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.SystemReport;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gizmos.GizmoCollector;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.LoggingLevelLoadListener;
import net.minecraft.server.notifications.EmptyNotificationService;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.ProfileResolver;
import net.minecraft.server.players.UserNameToIdResolver;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.debugchart.LocalSampleLogger;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.world.Difficulty;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.fabricmc.fabric.api.resource.v1.DataResourceStore;

final class WorldgenClusterScanner {
	private static final AtomicBoolean BOOTSTRAPPED = new AtomicBoolean(false);
	private static final Services NO_SERVICES = new Services(
		null,
		ServicesKeySet.EMPTY,
		null,
		new EmptyUserNameToIdResolver(),
		new EmptyProfileResolver()
	);

	public List<ScannedCluster> scan(OreSearchRequest request) throws OreSearchException {
		request.validateBaseConstraints();
		ensureBootstrapped();

		try {
			Files.createDirectories(request.runtimeDirectory());
		} catch (IOException exception) {
			throw new OreSearchException("Failed to prepare runtime directory: " + request.runtimeDirectory(), exception);
		}

		try {
			return runHeadlessScan(request);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new OreSearchException("Exact worldgen search was interrupted.", exception);
		}
	}

	private void ensureBootstrapped() {
		if (BOOTSTRAPPED.compareAndSet(false, true)) {
			SharedConstants.tryDetectVersion();
			Bootstrap.bootStrap();
			Bootstrap.validate();
			Util.startTimerHackThread();
		}
	}

	private List<ScannedCluster> runHeadlessScan(OreSearchRequest request) throws OreSearchException, InterruptedException {
		try {
			LevelStorageSource levelStorageSource = LevelStorageSource.createDefault(request.runtimeDirectory());
			try (LevelStorageSource.LevelStorageAccess storageAccess = levelStorageSource.createAccess("oreoverlay-search")) {
				PackRepository packRepository = ServerPacksSource.createPackRepository(storageAccess);
				SearchServer server = MinecraftServer.spin(thread -> SearchServer.create(thread, storageAccess, packRepository, request));
				server.getRunningThread().join();
				if (server.failure() != null) {
					throw server.failure();
				}
				return server.result();
			}
		} catch (IOException exception) {
			throw new OreSearchException("Failed to open search runtime storage.", exception);
		}
	}

	record ScannedCluster(String oreId, int x, int y, int z, int exactCount, double distance) {
	}

	private static final class SearchServer extends MinecraftServer {
		private final LocalSampleLogger sampleLogger = new LocalSampleLogger(4);
		private final Map<DataResourceStore.Key<?>, Object> dataResourceStore = new IdentityHashMap<>();
		private final OreSearchRequest request;
		private volatile List<ScannedCluster> result = List.of();
		private volatile RuntimeException failure;
		private boolean scanned;

		private SearchServer(
			Thread serverThread,
			LevelStorageSource.LevelStorageAccess storageAccess,
			PackRepository packRepository,
			WorldStem worldStem,
			OreSearchRequest request
		) {
			super(
				serverThread,
				storageAccess,
				packRepository,
				worldStem,
				Proxy.NO_PROXY,
				DataFixers.getDataFixer(),
				NO_SERVICES,
				LoggingLevelLoadListener.forDedicatedServer()
			);
			this.request = request;
		}

		static SearchServer create(
			Thread serverThread,
			LevelStorageSource.LevelStorageAccess storageAccess,
			PackRepository packRepository,
			OreSearchRequest request
		) {
			packRepository.reload();
			WorldDataConfiguration dataConfiguration = new WorldDataConfiguration(
				new DataPackConfig(List.of("vanilla"), List.of()),
				FeatureFlags.DEFAULT_FLAGS
			);
			var levelSettings = new net.minecraft.world.level.LevelSettings(
				"OreOverlay Search",
				GameType.CREATIVE,
				false,
				Difficulty.NORMAL,
				true,
				new net.minecraft.world.level.gamerules.GameRules(FeatureFlags.DEFAULT_FLAGS),
				dataConfiguration
			);
			WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packRepository, dataConfiguration, false, true);
			WorldLoader.InitConfig initConfig = new WorldLoader.InitConfig(
				packConfig,
				Commands.CommandSelection.DEDICATED,
				LevelBasedPermissionSet.OWNER
			);
			final long seed;
			try {
				seed = request.parsedSeed();
			} catch (OreSearchException exception) {
				throw new IllegalStateException(exception.getMessage(), exception);
			}

			try {
				WorldStem worldStem = Util.blockUntilDone(
					executor -> WorldLoader.load(
						initConfig,
						context -> createDataLoadOutput(context, levelSettings, seed),
						WorldStem::new,
						Util.backgroundExecutor(),
						executor
					)
				).get();
				return new SearchServer(serverThread, storageAccess, packRepository, worldStem, request);
			} catch (ExecutionException exception) {
				throw new IllegalStateException("Failed to initialize the 1.21.11 overworld generation path.", exception.getCause());
			} catch (Exception exception) {
				throw new IllegalStateException("Failed to initialize the search world stem.", exception);
			}
		}

		private static WorldLoader.DataLoadOutput<PrimaryLevelData> createDataLoadOutput(
			WorldLoader.DataLoadContext context,
			net.minecraft.world.level.LevelSettings levelSettings,
			long seed
		) {
			Registry<LevelStem> levelStemRegistry = new MappedRegistry<>(Registries.LEVEL_STEM, Lifecycle.stable()).freeze();
			HolderLookup.RegistryLookup<WorldPreset> presets = context.datapackWorldgen().lookupOrThrow(Registries.WORLD_PRESET);
			WorldDimensions.Complete dimensions = presets
				.getOrThrow(WorldPresets.NORMAL)
				.value()
				.createWorldDimensions()
				.bake(levelStemRegistry);
			WorldOptions worldOptions = new WorldOptions(seed, true, false);
			PrimaryLevelData levelData = new PrimaryLevelData(
				levelSettings,
				worldOptions,
				dimensions.specialWorldProperty(),
				dimensions.lifecycle()
			);
			return new WorldLoader.DataLoadOutput<>(levelData, dimensions.dimensionsRegistryAccess());
		}

		@Override
		public boolean initServer() {
			this.setPlayerList(new PlayerList(this, this.registries(), this.playerDataStorage, new EmptyNotificationService()) {
			});
			Gizmos.withCollector(GizmoCollector.NOOP);
			this.loadLevel();
			for (ServerLevel level : this.getAllLevels()) {
				level.noSave = true;
			}
			return true;
		}

		@Override
		public void tickServer(BooleanSupplier shouldKeepTicking) {
			super.tickServer(shouldKeepTicking);
			if (this.scanned) {
				return;
			}

			this.scanned = true;
			try {
				this.result = this.scanOverworld();
			} catch (RuntimeException exception) {
				this.failure = exception;
			} finally {
				this.halt(false);
			}
		}

		private List<ScannedCluster> scanOverworld() {
			ServerLevel level = this.overworld();
			ServerChunkCache chunkSource = level.getChunkSource();
			MutableBlockPos cursor = new MutableBlockPos();
			Set<Block> targetBlocks = blocksForOre(request.oreId());
			LongSet orePositions = new LongOpenHashSet();
			final int chunkRadius;
			try {
				chunkRadius = request.searchChunkRadius();
			} catch (OreSearchException exception) {
				throw new IllegalStateException(exception.getMessage(), exception);
			}

			for (int chunkX = request.originChunkX() - chunkRadius; chunkX <= request.originChunkX() + chunkRadius; chunkX++) {
				for (int chunkZ = request.originChunkZ() - chunkRadius; chunkZ <= request.originChunkZ() + chunkRadius; chunkZ++) {
					ChunkAccess chunkAccess = chunkSource.getChunk(chunkX, chunkZ, ChunkStatus.FULL, true);
					if (!(chunkAccess instanceof LevelChunk levelChunk)) {
						throw new IllegalStateException("Expected a fully generated chunk at " + chunkX + "," + chunkZ + ".");
					}

					ChunkPos chunkPos = levelChunk.getPos();
					for (int blockX = chunkPos.getMinBlockX(); blockX <= chunkPos.getMaxBlockX(); blockX++) {
						for (int blockZ = chunkPos.getMinBlockZ(); blockZ <= chunkPos.getMaxBlockZ(); blockZ++) {
							for (int blockY = level.getMinY(); blockY <= level.getMaxY(); blockY++) {
								cursor.set(blockX, blockY, blockZ);
								BlockState blockState = level.getBlockState(cursor);
								if (targetBlocks.contains(blockState.getBlock())) {
									orePositions.add(cursor.asLong());
								}
							}
						}
					}
				}
			}

			return clusterPositions(request, orePositions);
		}

		private List<ScannedCluster> clusterPositions(OreSearchRequest request, LongSet orePositions) {
			LongOpenHashSet remaining = new LongOpenHashSet();
			remaining.addAll(orePositions);
			LongArrayList stack = new LongArrayList();
			List<ScannedCluster> clusters = new ArrayList<>();

			LongIterator iterator = orePositions.iterator();
			while (iterator.hasNext()) {
				long start = iterator.nextLong();
				if (!remaining.remove(start)) {
					continue;
				}

				List<Long> cluster = new ArrayList<>();
				stack.add(start);
				while (!stack.isEmpty()) {
					long current = stack.removeLong(stack.size() - 1);
					cluster.add(current);

					int x = BlockPos.getX(current);
					int y = BlockPos.getY(current);
					int z = BlockPos.getZ(current);
					for (int deltaX = -1; deltaX <= 1; deltaX++) {
						for (int deltaY = -1; deltaY <= 1; deltaY++) {
							for (int deltaZ = -1; deltaZ <= 1; deltaZ++) {
								if (deltaX == 0 && deltaY == 0 && deltaZ == 0) {
									continue;
								}

								long neighbor = BlockPos.asLong(x + deltaX, y + deltaY, z + deltaZ);
								if (remaining.remove(neighbor)) {
									stack.add(neighbor);
								}
							}
						}
					}
				}

				clusters.add(toCluster(request, cluster));
			}

			clusters.sort(
				Comparator.comparingDouble(WorldgenClusterScanner.ScannedCluster::distance)
					.thenComparing(Comparator.comparingInt(WorldgenClusterScanner.ScannedCluster::exactCount).reversed())
					.thenComparingInt(WorldgenClusterScanner.ScannedCluster::x)
					.thenComparingInt(WorldgenClusterScanner.ScannedCluster::y)
					.thenComparingInt(WorldgenClusterScanner.ScannedCluster::z)
			);
			return List.copyOf(clusters);
		}

		private ScannedCluster toCluster(OreSearchRequest request, List<Long> cluster) {
			double sumX = 0.0d;
			double sumY = 0.0d;
			double sumZ = 0.0d;
			for (long packed : cluster) {
				sumX += BlockPos.getX(packed);
				sumY += BlockPos.getY(packed);
				sumZ += BlockPos.getZ(packed);
			}

			double centerX = sumX / cluster.size();
			double centerY = sumY / cluster.size();
			double centerZ = sumZ / cluster.size();
			long best = cluster.get(0);
			double bestDistance = Double.MAX_VALUE;
			for (long packed : cluster) {
				double deltaX = BlockPos.getX(packed) - centerX;
				double deltaY = BlockPos.getY(packed) - centerY;
				double deltaZ = BlockPos.getZ(packed) - centerZ;
				double score = deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ;
				if (score < bestDistance) {
					best = packed;
					bestDistance = score;
				}
			}

			int x = BlockPos.getX(best);
			int y = BlockPos.getY(best);
			int z = BlockPos.getZ(best);
			double distance = Math.abs(request.originX() - x) + Math.abs(request.originY() - y) + Math.abs(request.originZ() - z);
			return new ScannedCluster(request.oreId(), x, y, z, cluster.size(), distance);
		}

		private static Set<Block> blocksForOre(String oreId) {
			return switch (oreId) {
				case "diamond" -> Set.of(Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE);
				case "redstone" -> Set.of(Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE);
				case "iron" -> Set.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE);
				case "gold" -> Set.of(Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE);
				case "emerald" -> Set.of(Blocks.EMERALD_ORE, Blocks.DEEPSLATE_EMERALD_ORE);
				case "lapis" -> Set.of(Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE);
				case "coal" -> Set.of(Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE);
				case "copper" -> Set.of(Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE);
				default -> throw new IllegalStateException("Unsupported exact ore search: " + oreId);
			};
		}

		List<ScannedCluster> result() {
			return result;
		}

		RuntimeException failure() {
			return failure;
		}

		@Override
		public SampleLogger getTickTimeLogger() {
			return this.sampleLogger;
		}

		@Override
		public boolean isTickTimeLoggingEnabled() {
			return false;
		}

		@Override
		public void waitUntilNextTick() {
			this.runAllTasks();
		}

		@Override
		public SystemReport fillServerSystemReport(SystemReport report) {
			report.setDetail("Type", "OreOverlay search helper");
			return report;
		}

		@Override
		public void onServerCrash(net.minecraft.CrashReport report) {
			super.onServerCrash(report);
			this.failure = new IllegalStateException(report.getFriendlyReport(net.minecraft.ReportType.CRASH));
		}

		@Override
		public boolean isHardcore() {
			return false;
		}

		@Override
		public LevelBasedPermissionSet operatorUserPermissions() {
			return LevelBasedPermissionSet.OWNER;
		}

		@Override
		public PermissionSet getFunctionCompilationPermissions() {
			return LevelBasedPermissionSet.OWNER;
		}

		@Override
		public boolean shouldRconBroadcast() {
			return false;
		}

		@Override
		public boolean isDedicatedServer() {
			return false;
		}

		@Override
		public int getRateLimitPacketsPerSecond() {
			return 0;
		}

		@Override
		public boolean useNativeTransport() {
			return false;
		}

		@Override
		public boolean isPublished() {
			return false;
		}

		@Override
		public boolean shouldInformAdmins() {
			return false;
		}

		@Override
		public boolean isSingleplayerOwner(NameAndId profile) {
			return false;
		}

		@Override
		public int getMaxPlayers() {
			return 1;
		}

		@Override
		public <T> T getOrThrow(DataResourceStore.Key<T> key) {
			return castStoredValue(Objects.requireNonNull(this.dataResourceStore.get(key)));
		}

		@SuppressWarnings("unchecked")
		private static <T> T castStoredValue(Object value) {
			return (T) value;
		}
	}

	private static final class EmptyUserNameToIdResolver implements UserNameToIdResolver {
		@Override
		public void add(NameAndId profile) {
		}

		@Override
		public Optional<NameAndId> get(String username) {
			return Optional.empty();
		}

		@Override
		public Optional<NameAndId> get(UUID uuid) {
			return Optional.empty();
		}

		@Override
		public void resolveOfflineUsers(boolean resolve) {
		}

		@Override
		public void save() {
		}
	}

	private static final class EmptyProfileResolver implements ProfileResolver {
		@Override
		public Optional<GameProfile> fetchByName(String name) {
			return Optional.empty();
		}

		@Override
		public Optional<GameProfile> fetchById(UUID uuid) {
			return Optional.empty();
		}
	}
}
