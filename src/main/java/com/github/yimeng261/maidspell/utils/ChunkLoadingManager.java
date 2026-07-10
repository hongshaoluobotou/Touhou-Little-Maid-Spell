package com.github.yimeng261.maidspell.utils;

import com.github.tartaricacid.touhoulittlemaid.api.event.MaidTickEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.yimeng261.maidspell.Global;
import com.github.yimeng261.maidspell.MaidSpellMod;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraftforge.common.world.ForgeChunkManager;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import com.github.yimeng261.maidspell.spell.manager.BaubleStateManager;
import com.github.yimeng261.maidspell.item.MaidSpellItems;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Mod.EventBusSubscriber(modid = MaidSpellMod.MOD_ID)
public class ChunkLoadingManager {
    private static final ExecutorService CHUNK_GENERATION_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "maidspell-chunk-generation");
        thread.setDaemon(true);
        return thread;
    });

    private static final Map<UUID, Set<ChunkKey>> maidChunkPositions = new ConcurrentHashMap<>();

    private static final Map<ChunkKey, ChunkTimer> chunkTimers = new ConcurrentHashMap<>();

    private static final int CHECK_INTERVAL_TICKS = 20;
    private static final int DEFAULT_CHUNK_LIFETIME_TICKS = CHECK_INTERVAL_TICKS * 10;

    public static final class ChunkKey {
        private final ChunkPos chunkPos;
        private final ResourceKey<Level> dimension;

        public ChunkKey(ChunkPos chunkPos, ResourceKey<Level> dimension) {
            this.chunkPos = chunkPos;
            this.dimension = dimension;
        }

        public ChunkKey(ChunkPos chunkPos, ServerLevel level) {
            this(chunkPos, level.dimension());
        }

        public ChunkPos chunkPos() {
            return chunkPos;
        }

        public ResourceKey<Level> dimension() {
            return dimension;
        }

        @Nullable
        public ServerLevel getLevel() {
            MinecraftServer server = getCurrentServer();
            if (server == null) {
                return null;
            }
            return server.getLevel(dimension);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ChunkKey other)) return false;
            return chunkPos.equals(other.chunkPos) && dimension.equals(other.dimension);
        }

        @Override
        public int hashCode() {
            return Objects.hash(chunkPos, dimension);
        }

        @Override
        public String toString() {
            return chunkPos + " (" + dimension.location() + ")";
        }
    }

    private static class ChunkTimer {
        private int remainingTicks;
        private final Set<UUID> associatedMaids;
        private final Set<UUID> loaders;
        private final ChunkKey chunkKey;

        public ChunkTimer(ChunkKey chunkKey, int initialTicks) {
            this.chunkKey = chunkKey;
            this.remainingTicks = initialTicks;
            this.associatedMaids = ConcurrentHashMap.newKeySet();
            this.loaders = ConcurrentHashMap.newKeySet();
        }

        public void addMaid(UUID maidId) {
            associatedMaids.add(maidId);
            loaders.add(maidId);
        }

        public void removeMaid(UUID maidId) {
            associatedMaids.remove(maidId);
        }

        public void removeLoader(UUID maidId) {
            loaders.remove(maidId);
        }

        public Set<UUID> getAssociatedMaids() {
            return new HashSet<>(associatedMaids);
        }

        public Set<UUID> getLoaders() {
            return new HashSet<>(loaders);
        }

        public void update() {
            remainingTicks = Math.max(0, remainingTicks - CHECK_INTERVAL_TICKS);
        }

        public boolean isExpired() {
            return remainingTicks <= 0;
        }

        @Override
        public String toString() {
            return String.format("ChunkTimer{%s, ticks=%d, maids=%s}",
                chunkKey, remainingTicks, associatedMaids);
        }
    }

    public static void enableChunkLoading(EntityMaid maid) {
        if (maid == null || maid.level().isClientSide()) {
            return;
        }

        UUID maidId = maid.getUUID();
        ServerLevel serverLevel = (ServerLevel) maid.level();
        ChunkPos chunkPos = maid.chunkPosition();

        ChunkKey chunkKey = new ChunkKey(chunkPos, serverLevel);

        cleanupOldChunks(maidId, chunkKey);

        performChunkOperation(maidId, chunkKey, true);
    }

    private static void cleanupOldChunks(UUID maidId, ChunkKey currentChunkKey) {
        Set<ChunkKey> oldChunks = maidChunkPositions.get(maidId);
        if (oldChunks == null) {
            return;
        }

        Iterator<ChunkKey> it = oldChunks.iterator();
        while (it.hasNext()) {
            ChunkKey oldKey = it.next();
            if (oldKey.equals(currentChunkKey)) {
                continue;
            }

            ServerLevel oldLevel = oldKey.getLevel();
            if (oldLevel != null) {
                ForgeChunkManager.forceChunk(oldLevel, MaidSpellMod.MOD_ID, maidId,
                    oldKey.chunkPos().x, oldKey.chunkPos().z, false, true);
            }

            ChunkTimer oldTimer = chunkTimers.get(oldKey);
            if (oldTimer != null) {
                oldTimer.removeMaid(maidId);
                oldTimer.removeLoader(maidId);
            }

            it.remove();
        }

        if (oldChunks.isEmpty()) {
            maidChunkPositions.remove(maidId);
        }
    }

    public static void preloadTeleportTarget(EntityMaid maid, Vec3 targetPos, ServerLevel level) {
        if (maid == null || targetPos == null) {
            return;
        }

        UUID maidId = maid.getUUID();
        ChunkPos targetChunk = new ChunkPos(BlockPos.containing(targetPos));
        ChunkKey targetKey = new ChunkKey(targetChunk, level);

        Global.LOGGER.debug("女仆 {} 预加载传送目标区块: {}", maidId, targetKey);

        try {
            MinecraftServer server = maid.getServer();
            if (server == null) return;

            performChunkOperation(maidId, targetKey, true, DEFAULT_CHUNK_LIFETIME_TICKS / 2);

        } catch (Exception e) {
            Global.LOGGER.error("预加载女仆 {} 传送目标区块时发生错误", maidId, e);
        }
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (event.getServer().getTickCount() % CHECK_INTERVAL_TICKS == 0) {
            processChunkTimers();
        }
    }

    @SubscribeEvent
    public static void onoMaidTick(MaidTickEvent event) {
        EntityMaid maid = event.getMaid();
        if (maid.level().isClientSide()) {
            return;
        }
        if(maid.tickCount % 20 == 0) {
        }
    }

    private static final List<ChunkKey> reusableExpiredChunks = new ArrayList<>();

    private static void processChunkTimers() {
        if (chunkTimers.isEmpty()) {
            return;
        }

        reusableExpiredChunks.clear();

        MinecraftServer server = getCurrentServer();

        if (server == null) {
            return;
        }

        for (Map.Entry<ChunkKey, ChunkTimer> entry : chunkTimers.entrySet()) {
            ChunkKey chunkKey = entry.getKey();
            ChunkTimer timer = entry.getValue();

            ServerLevel level = chunkKey.getLevel();
            if (level == null) {
                reusableExpiredChunks.add(chunkKey);
                continue;
            }

            boolean hasValidMaid = false;
            for (UUID maidId : timer.getAssociatedMaids()) {
                try {
                    boolean isValid = false;
                    if (level.getEntity(maidId) instanceof EntityMaid maid) {
                        isValid = BaubleStateManager.hasBauble(maid, MaidSpellItems.ANCHOR_CORE)
                                && maid.chunkPosition().equals(chunkKey.chunkPos());
                    }
                    if (isValid) {
                        hasValidMaid = true;
                    } else {
                        timer.removeMaid(maidId);
                        ForgeChunkManager.forceChunk(level, MaidSpellMod.MOD_ID, maidId,
                            chunkKey.chunkPos().x, chunkKey.chunkPos().z, false, true);
                        timer.removeLoader(maidId);
                    }
                } catch (Exception e) {
                    timer.removeMaid(maidId);
                    Global.LOGGER.debug("获取女仆实体 {} 时发生错误: {}", maidId, e.getMessage());
                }
            }

            if (!hasValidMaid) {
                timer.update();
                if (timer.isExpired()) {
                    reusableExpiredChunks.add(chunkKey);
                }
            } else {
                timer.remainingTicks = DEFAULT_CHUNK_LIFETIME_TICKS;
            }
        }

        for (ChunkKey expiredChunk : reusableExpiredChunks) {
            unloadExpiredChunk(expiredChunk);
        }

        if (!reusableExpiredChunks.isEmpty()) {
            Global.LOGGER.debug("卸载了 {} 个过期区块", reusableExpiredChunks.size());
        }
    }

    private static void unloadExpiredChunk(ChunkKey chunkKey) {
        ChunkTimer timer = chunkTimers.remove(chunkKey);
        if (timer == null) {
            return;
        }

        ServerLevel serverLevel = chunkKey.getLevel();
        if (serverLevel == null) {
            Global.LOGGER.warn("无法找到维度 {} 来卸载区块，清理追踪数据", chunkKey.dimension().location());
            for (UUID maidId : timer.getLoaders()) {
                Set<ChunkKey> chunks = maidChunkPositions.get(maidId);
                if (chunks != null) {
                    chunks.remove(chunkKey);
                    if (chunks.isEmpty()) {
                        maidChunkPositions.remove(maidId);
                    }
                }
            }
            return;
        }

        for (UUID maidId : timer.getLoaders()) {
            performChunkOperation(maidId, chunkKey, false);
        }

        Global.LOGGER.debug("卸载过期区块: {} (loaders: {})", chunkKey, timer.getLoaders());
    }

    public static MinecraftServer getCurrentServer() {
        return net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
    }

    // ===== 私有辅助方法 =====
    private static boolean performChunkOperation(UUID maidId, ChunkKey info, boolean enable) {
        return performChunkOperation(maidId, info, enable, DEFAULT_CHUNK_LIFETIME_TICKS);
    }

    private static boolean performChunkOperation(UUID maidId, ChunkKey info, boolean enable, int lifetimeTicks) {
        ServerLevel serverLevel = info.getLevel();
        ChunkPos chunkPos = info.chunkPos();

        if(serverLevel == null){
            return false;
        }

        boolean isChunkLoaded = isChunkGenerated(serverLevel, chunkPos);

        if (enable && !isChunkLoaded) {
            generateChunkAsync(serverLevel, chunkPos, maidId, info, lifetimeTicks);

            ChunkTimer timer = chunkTimers.computeIfAbsent(info, k->new ChunkTimer(info, lifetimeTicks));
            timer.addMaid(maidId);

            return true;
        } else {
            ForgeChunkManager.forceChunk(serverLevel, MaidSpellMod.MOD_ID, maidId, chunkPos.x, chunkPos.z, enable, true);
        }

        ChunkLoadingData data = ChunkLoadingData.get(serverLevel.getServer());
        data.updateMaidPosition(maidId, info, enable);
        if (enable) {
            ChunkTimer timer = chunkTimers.computeIfAbsent(info, k->new ChunkTimer(info, lifetimeTicks));
            timer.addMaid(maidId);
        }

        return true;
    }

    private static void generateChunkAsync(ServerLevel level, ChunkPos chunkPos, UUID maidId, ChunkKey info, int lifetimeTicks) {
        CompletableFuture.supplyAsync(() -> {
            try {
                Global.LOGGER.debug("异步生成区块开始: [{}, {}]", chunkPos.x, chunkPos.z);

                ChunkAccess chunk = level.getChunkSource().getChunk(chunkPos.x, chunkPos.z, ChunkStatus.FULL, true);

                Global.LOGGER.debug("异步生成区块完成: [{}, {}]", chunkPos.x, chunkPos.z);
                return chunk != null;
            } catch (Exception e) {
                Global.LOGGER.error("异步生成区块 [{}, {}] 时发生错误", chunkPos.x, chunkPos.z, e);
                return false;
            }
        }, CHUNK_GENERATION_EXECUTOR).thenAcceptAsync(success -> {
            if (success) {
                level.getServer().execute(() -> {
                    try {
                        Global.LOGGER.debug("区块生成成功，启用强制加载: [{}, {}]", chunkPos.x, chunkPos.z);
                        ForgeChunkManager.forceChunk(level, MaidSpellMod.MOD_ID, maidId, chunkPos.x, chunkPos.z, true, true);

                        ChunkLoadingData data = ChunkLoadingData.get(level.getServer());
                        data.updateMaidPosition(maidId, info, true);
                    } catch (Exception e) {
                        Global.LOGGER.error("启用强制加载失败: [{}, {}]", chunkPos.x, chunkPos.z, e);
                    }
                });
            } else {
                Global.LOGGER.warn("区块 [{}, {}] 生成失败，跳过强制加载", chunkPos.x, chunkPos.z);
            }
        });
    }

    private static boolean isChunkGenerated(ServerLevel level, ChunkPos chunkPos) {
        try {
            return level.getChunkSource().getChunkNow(chunkPos.x, chunkPos.z) != null;
        } catch (Exception e) {
            Global.LOGGER.warn("检查区块 {} 是否生成时发生错误: {}", chunkPos, e.getMessage());
            return false;
        }
    }

    // ===== 全局数据保存类 =====

    public static class ChunkLoadingData extends SavedData {
        private static final String DATA_NAME = "maidspell_chunk_loading";

        public ChunkLoadingData() {
        }

        public ChunkLoadingData(CompoundTag tag) {
            load(tag);
        }

        @SuppressWarnings("removal")
        public static ChunkLoadingData load(CompoundTag tag) {
            ChunkLoadingData data = new ChunkLoadingData();

            CompoundTag maidsTag = tag.getCompound("maids");
            int loadedCount = 0;

            for (String uuidStr : maidsTag.getAllKeys()) {
                try {
                    UUID maidId = UUID.fromString(uuidStr);
                    CompoundTag maidTag = maidsTag.getCompound(uuidStr);

                    CompoundTag chunksTag = maidTag.getCompound("chunks");
                    Set<ChunkKey> chunks = ConcurrentHashMap.newKeySet();

                    for (String chunkIdxStr : chunksTag.getAllKeys()) {
                        CompoundTag chunkTag = chunksTag.getCompound(chunkIdxStr);

                        int chunkX = chunkTag.getInt("x");
                        int chunkZ = chunkTag.getInt("z");
                        ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);

                        String dimensionStr = chunkTag.getString("dimension");
                        ResourceKey<Level> dimension = ResourceKey.create(
                            net.minecraft.core.registries.Registries.DIMENSION,
                            new ResourceLocation(dimensionStr)
                        );
                        ChunkKey chunkKey = new ChunkKey(chunkPos, dimension);
                        ChunkTimer timer = chunkTimers.computeIfAbsent(chunkKey, k -> new ChunkTimer(chunkKey, DEFAULT_CHUNK_LIFETIME_TICKS));
                        timer.addMaid(maidId);
                        chunks.add(chunkKey);
                    }

                    if (!chunks.isEmpty()) {
                        maidChunkPositions.put(maidId, chunks);
                        loadedCount++;
                    }
                } catch (Exception e) {
                    Global.LOGGER.error("加载女仆 {} 的区块数据时发生错误", uuidStr, e);
                }
            }

            Global.LOGGER.info("成功加载 {} 个女仆的区块加载数据", loadedCount);
            return data;
        }

        @Override
        public @NotNull CompoundTag save(@NotNull CompoundTag tag) {
            CompoundTag maidsTag = new CompoundTag();

            for (Map.Entry<UUID, Set<ChunkKey>> entry : maidChunkPositions.entrySet()) {
                UUID maidId = entry.getKey();
                Set<ChunkKey> chunks = entry.getValue();

                if (chunks.isEmpty()) {
                    continue;
                }

                CompoundTag maidTag = new CompoundTag();
                CompoundTag chunksTag = new CompoundTag();

                int idx = 0;
                for (ChunkKey chunkKey : chunks) {
                    CompoundTag chunkTag = new CompoundTag();
                    chunkTag.putInt("x", chunkKey.chunkPos().x);
                    chunkTag.putInt("z", chunkKey.chunkPos().z);
                    chunkTag.putString("dimension", chunkKey.dimension().location().toString());

                    chunksTag.put(String.valueOf(idx++), chunkTag);
                }

                maidTag.put("chunks", chunksTag);
                maidsTag.put(maidId.toString(), maidTag);
            }

            tag.put("maids", maidsTag);
            Global.LOGGER.debug("成功保存 {} 个女仆的区块加载数据", maidChunkPositions.size());
            return tag;
        }

        public void updateMaidPosition(UUID maidId, ChunkKey info, boolean add) {
            if (add) {
                maidChunkPositions.computeIfAbsent(maidId, k -> ConcurrentHashMap.newKeySet()).add(info);
            } else {
                Set<ChunkKey> chunks = maidChunkPositions.get(maidId);
                if (chunks != null) {
                    chunks.remove(info);
                    if (chunks.isEmpty()) {
                        maidChunkPositions.remove(maidId);
                    }
                }
            }
            setDirty();
        }

        public static ChunkLoadingData get(MinecraftServer server) {
            return server.overworld().getDataStorage().computeIfAbsent(
                ChunkLoadingData::load,
                ChunkLoadingData::new,
                DATA_NAME
            );
        }
    }

    // ===== 服务器事件处理 =====

    @SubscribeEvent
    public static void onServerStarting(ServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        maidChunkPositions.clear();
        chunkTimers.clear();

        try {
            ChunkLoadingData.get(server);

            if (!maidChunkPositions.isEmpty()) {
                Global.LOGGER.info("服务器启动时发现 {} 个女仆的区块加载配置", maidChunkPositions.size());
            }
        } catch (Exception e) {
            Global.LOGGER.error("服务器启动时加载区块加载数据发生错误", e);
        }
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        if (maidChunkPositions.isEmpty()) {
            return;
        }

        Global.LOGGER.info("服务器启动完成，开始恢复 {} 个女仆的区块加载配置...", maidChunkPositions.size());

        int restoredCount = 0;
        for (Map.Entry<UUID, Set<ChunkKey>> entry : maidChunkPositions.entrySet()) {
            UUID maidId = entry.getKey();
            Set<ChunkKey> chunks = entry.getValue();

            for (ChunkKey info : chunks) {
                if (performChunkOperation(maidId, info, true)) {
                    restoredCount++;
                }
            }
        }

        Global.LOGGER.info("服务器启动时成功恢复了 {} 个区块的加载", restoredCount);
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        CHUNK_GENERATION_EXECUTOR.shutdownNow();
        maidChunkPositions.clear();
        chunkTimers.clear();
    }
}
