package com.seibel.distanthorizons.forge17;

import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.common.wrappers.world.ServerLevelWrapper;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhChunkPos;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.IWorldAccess;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Collects block notifications and captures a bounded amount of live terrain at tick end. */
final class ServerTerrainUpdates
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final int MAX_PENDING_CHUNKS = 1024;
	private static final int MAX_LOOKUPS_PER_TICK = 16;
	private static final int COALESCE_TICKS = 2;
	private static final int MAX_PENDING_TICKS = 200;
	private static final long CAPTURE_BUDGET_NANOS = 2_000_000L;

	private final Map<WorldServer, Listener> worlds = new IdentityHashMap<>();
	private final ArrayDeque<Listener> readyWorlds = new ArrayDeque<>();
	private Thread owner;
	private long tick;
	private int pendingCount;
	private boolean attemptedCapture;

	void attach(WorldServer world)
	{
		if (this.worlds.containsKey(world)) return;
		this.owner = Thread.currentThread();
		Listener listener = new Listener(world);
		this.worlds.put(world, listener);
		world.addWorldAccess(listener);
	}

	void detach(WorldServer world)
	{
		Listener listener = this.worlds.remove(world);
		if (listener == null) return;
		world.removeWorldAccess(listener);
		this.readyWorlds.remove(listener);
		this.pendingCount -= listener.pending.size();
		listener.pending.clear();
	}

	void clear()
	{
		for (Listener listener : this.worlds.values()) listener.world.removeWorldAccess(listener);
		this.worlds.clear();
		this.readyWorlds.clear();
		this.pendingCount = 0;
		this.owner = null;
	}

	void tick()
	{
		if (Thread.currentThread() != this.owner) return;
		this.tick++;
		if (this.readyWorlds.isEmpty()) return;

		this.attemptedCapture = false;
		int sleeping = 0;
		long deadline = System.nanoTime() + CAPTURE_BUDGET_NANOS;
		for (int visits = 0; visits < MAX_LOOKUPS_PER_TICK && !this.attemptedCapture
			&& sleeping < this.readyWorlds.size() && System.nanoTime() < deadline; visits++)
		{
			Listener listener = this.readyWorlds.removeFirst();
			if (listener.processOne()) sleeping = 0;
			else sleeping++;
			if (!listener.pending.isEmpty()) this.readyWorlds.addLast(listener);
		}
	}

	private final class Listener implements IWorldAccess
	{
		final WorldServer world;
		final LinkedHashMap<Long, PendingEdit> pending = new LinkedHashMap<>();
		boolean captureFailed;

		Listener(WorldServer world) { this.world = world; }

		@Override
		public void markBlockForUpdate(int x, int y, int z)
		{
			if (Thread.currentThread() != owner || pendingCount >= MAX_PENDING_CHUNKS) return;
			long key = ChunkCoordIntPair.chunkXZ2Int(x >> 4, z >> 4);
			if (this.pending.containsKey(key)) return;
			if (this.pending.isEmpty()) readyWorlds.addLast(this);
			this.pending.put(key, new PendingEdit(tick));
			pendingCount++;
		}

		boolean processOne()
		{
			Map.Entry<Long, PendingEdit> entry = this.pending.entrySet().iterator().next();
			PendingEdit edit = entry.getValue();
			if (edit.eligibleTick > tick) return false;

			long key = entry.getKey();
			DhChunkPos pos = new DhChunkPos((int) key, (int) (key >>> 32));
			Chunk chunk = this.loadedChunk(pos);
			boolean handled = chunk == null || tick - edit.firstTick >= MAX_PENDING_TICKS;
			if (!handled && ChunkWrapper.canSaveChunk(chunk))
			{
				ServerLevelWrapper level = ServerLevelWrapper.getWrapper(this.world);
				try
				{
					handled = SharedApi.INSTANCE.applyChangedServerChunk(pos, level, () ->
					{
						attemptedCapture = true;
						return ServerChunkSnapshot.capture(chunk, level, this::loadedChunk);
					});
					this.captureFailed = false;
				}
				catch (RuntimeException ex)
				{
					if (!this.captureFailed) LOGGER.error("Unable to capture changed LOD chunk ["+pos+"].", ex);
					this.captureFailed = true;
					handled = true;
				}
			}

			this.pending.remove(key);
			if (handled) pendingCount--;
			else
			{
				edit.eligibleTick = tick + 1;
				this.pending.put(key, edit);
			}
			return true;
		}

		private Chunk loadedChunk(DhChunkPos pos)
		{
			if (!(this.world.getChunkProvider() instanceof ChunkProviderServer)) return null;
			ChunkProviderServer provider = (ChunkProviderServer) this.world.getChunkProvider();
			// A direct lookup cannot make Forge load or generate a missing chunk.
			Chunk chunk = (Chunk) provider.id2ChunkMap.getValueByKey(ChunkCoordIntPair.chunkXZ2Int(pos.getX(), pos.getZ()));
			return chunk != null && chunk.isChunkLoaded && chunk.worldObj == this.world ? chunk : null;
		}

		@Override public void markBlockForRenderUpdate(int x, int y, int z) { }
		@Override public void markBlockRangeForRenderUpdate(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) { }
		@Override public void playSound(String sound, double x, double y, double z, float volume, float pitch) { }
		@Override public void playSoundToNearExcept(EntityPlayer player, String sound, double x, double y, double z, float volume, float pitch) { }
		@Override public void spawnParticle(String particle, double x, double y, double z, double speedX, double speedY, double speedZ) { }
		@Override public void onEntityCreate(Entity entity) { }
		@Override public void onEntityDestroy(Entity entity) { }
		@Override public void playRecord(String record, int x, int y, int z) { }
		@Override public void broadcastSound(int sound, int x, int y, int z, int data) { }
		@Override public void playAuxSFX(EntityPlayer player, int sound, int x, int y, int z, int data) { }
		@Override public void destroyBlockPartially(int breaker, int x, int y, int z, int progress) { }
		@Override public void onStaticEntitiesChanged() { }
	}

	private static final class PendingEdit
	{
		final long firstTick;
		long eligibleTick;

		PendingEdit(long tick)
		{
			this.firstTick = tick;
			this.eligibleTick = tick + COALESCE_TICKS;
		}
	}
}
