package com.seibel.distanthorizons.core.api.internal.chunkUpdating;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.seibel.distanthorizons.core.api.internal.ClientApi;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.MinecraftTextFormat;
import com.seibel.distanthorizons.core.generation.DhLightingEngine;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.logging.f3.F3Screen;
import com.seibel.distanthorizons.core.pos.DhChunkPos;
import com.seibel.distanthorizons.core.util.LodUtil;
import com.seibel.distanthorizons.core.util.ThreadUtil;
import com.seibel.distanthorizons.core.util.threading.PriorityTaskPicker;
import com.seibel.distanthorizons.core.util.threading.ThreadPoolUtil;
import com.seibel.distanthorizons.core.world.EWorldEnvironment;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftClientWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftSharedWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;


/**
 * @see WorldChunkUpdateManager
 */
public class ChunkUpdateQueueManager implements AutoCloseable
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final IMinecraftClientWrapper MC_CLIENT = SingletonInjector.INSTANCE.get(IMinecraftClientWrapper.class);
	private static final IMinecraftSharedWrapper MC_SHARED = SingletonInjector.INSTANCE.get(IMinecraftSharedWrapper.class);
	
	/**
	 * how many chunks can be queued for updating per thread + player (in multiplayer), 
	 * used to prevent updates from infinitely pilling up if the user flies around extremely fast 
	 */
	public static final int MAX_UPDATING_CHUNK_COUNT_PER_THREAD_AND_PLAYER = 1_000;
	
	/** how many milliseconds must pass before an overloaded message can be sent in chat or the log */
	public static final int MIN_MS_BETWEEN_OVERLOADED_LOG_MESSAGE = 30_000;
	
	public static final long UPDATE_DEBOUNCE_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
	
	/** how long to wait between queue checks if the queue was empty */
	private static final int PROCESS_QUEUE_DELAY_MS = 50;
	private static final int MAX_ACTIVE_CHANGED_CHUNKS = 4;
	
	
	
	private static long lastOverloadedLogMessageMsTime = 0;
	
	
	
	private final Set<DhChunkPos> ignoredChunkPosSet = Collections.newSetFromMap(new ConcurrentHashMap<>());
	// Guarded by this manager's monitor. Workers for the same position must publish in order.
	private final Set<DhChunkPos> activeChangedChunks = new HashSet<>();
	private final Map<DhChunkPos, Integer> activeRoutineChunks = new HashMap<>();
	private final Map<DhChunkPos, ChunkUpdateData> routineAfterChange = new HashMap<>();
	private volatile boolean closed;
	
	private final ExecutorService queueingThread;
	private long retryDispatchAt = System.nanoTime();
	
	public final ChunkPosQueue updateQueue;
	public final ChunkPosQueue preUpdateQueue;
	
	/** 
	 * tracking nearby chunks is necessary for lighting
	 * to propagate across chunk borders.
	 */
	public final Cache<DhChunkPos, IChunkWrapper> queuedChunkWrapperByChunkPos = 
		CacheBuilder.newBuilder()
		// expire after access is so the chunks can be used for their adjacents
		.expireAfterAccess(10, TimeUnit.SECONDS)
		.build();
	
	/** dynamically changes based on the number of threads currently available */
	public int maxSize = 500;
	
	/** used to prevent flickering */
	public long lastMsTimeShownActiveInF3Screen = System.currentTimeMillis();
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	public ChunkUpdateQueueManager(String levelId)
	{
		this.updateQueue = new ChunkPosQueue(UPDATE_DEBOUNCE_NANOS);
		this.preUpdateQueue = new ChunkPosQueue();
		
		this.queueingThread = ThreadUtil.makeSingleThreadPool("Chunk Update Queue ["+levelId+"]");
		this.queueingThread.execute(this::runQueueingLoop);
	}
	
	//endregion
	
	
	
	//==================//
	// list/set methods //
	//==================//
	//region
	
	public synchronized boolean contains(DhChunkPos pos)
	{ 
		return this.updateQueue.contains(pos)
			|| this.ignoredChunkPosSet.contains(pos)	
			|| this.preUpdateQueue.contains(pos);
	}

	public synchronized boolean canQueueChangedChunk(DhChunkPos pos)
	{
		return !this.closed && !this.ignoredChunkPosSet.contains(pos)
			&& this.activeChangedChunks.size() < MAX_ACTIVE_CHANGED_CHUNKS
			&& !this.activeChangedChunks.contains(pos) && !this.activeRoutineChunks.containsKey(pos);
	}

	public boolean tryQueueChangedChunk(IChunkWrapper snapshot, IDhLevel level, BooleanSupplier levelIsCurrent)
	{
		PriorityTaskPicker.Executor executor = ThreadPoolUtil.getChunkToLodBuilderExecutor();
		if (executor == null) return false;
		DhChunkPos pos = snapshot.getChunkPos();
		synchronized (this)
		{
			if (!this.canQueueChangedChunk(pos)) return false;
			this.activeChangedChunks.add(pos);
			this.preUpdateQueue.remove(pos);
			this.updateQueue.remove(pos);
			this.queuedChunkWrapperByChunkPos.invalidate(pos);
		}
		try
		{
			executor.executePrioritized(() ->
			{
				try
				{
					if (this.closed || !levelIsCurrent.getAsBoolean()) return;
					snapshot.createDhHeightMaps();
					int hash = snapshot.getBlockBiomeHashCode();
					if (this.closed || !levelIsCurrent.getAsBoolean()) return;
					level.updateBeaconBeamsForChunk(snapshot, new ArrayList<>(0));
					// The routine hash samples only part of the chunk. A recorded edit
					// can affect an unsampled block, so always convert this snapshot.
					level.updateChunkAsync(snapshot, hash);
				}
				catch (RuntimeException ex)
				{
					LOGGER.error("Unable to rebuild changed LOD chunk ["+pos+"].", ex);
				}
				finally
				{
					this.finishChangedChunk(pos);
				}
			});
			return true;
		}
		catch (RejectedExecutionException ex)
		{
			this.finishChangedChunk(pos);
			return false;
		}
	}

	private synchronized void finishChangedChunk(DhChunkPos pos)
	{
		this.activeChangedChunks.remove(pos);
		ChunkUpdateData deferred = this.routineAfterChange.remove(pos);
		if (deferred != null) this.addItemToPreUpdateQueue(pos, deferred);
	}
	
	public synchronized void clear()
	{
		this.updateQueue.clear();
		this.preUpdateQueue.clear();
		this.ignoredChunkPosSet.clear();
		this.routineAfterChange.clear();
	}
	public int getQueuedCount() { return this.updateQueue.getQueuedCount() + this.preUpdateQueue.getQueuedCount(); }
	
	public boolean updateQueuesEmpty()
	{
		return this.updateQueue.isEmpty()
				&& this.preUpdateQueue.isEmpty();
	}
	
	/**
	 * Adds an item to the pre-update queue of chunks that might need to be updated.
	 * If there are no more slots, replaces the item furthest from the center in the update queue.
	 */
	public void addItemToPreUpdateQueue(DhChunkPos pos, ChunkUpdateData updateData)
	{ this.addItemToQueue(pos, updateData, this.preUpdateQueue); }
	
	public void addItemToUpdateQueue(DhChunkPos pos, ChunkUpdateData updateData)
	{ this.addItemToQueue(pos, updateData, this.updateQueue); }
	
	private synchronized void addItemToQueue(DhChunkPos pos, ChunkUpdateData updateData, ChunkPosQueue queue)
	{
		if (this.closed) return;
		if (this.activeChangedChunks.contains(pos))
		{
			// A save may observe a later edit that never sent a block notification.
			this.routineAfterChange.put(pos, updateData);
			return;
		}
		int remainingSlots = this.maxSize - this.getQueuedCount();
		
		// If no slots are left, get one by removing the item furthest from the center
		if (remainingSlots <= 0)
		{
			ChunkUpdateData removedData = queue.popFurthest();
			if (removedData != null)
			{
				this.queuedChunkWrapperByChunkPos.invalidate(removedData.chunkWrapper.getChunkPos());
			}
		}
		
		queue.addItem(pos,updateData);
		this.notifyAll();
		this.queuedChunkWrapperByChunkPos.put(pos, updateData.chunkWrapper); // replaces the queued chunk if present to use the new data
		
		remainingSlots = this.maxSize - this.getQueuedCount();
		if (remainingSlots <= 0)
		{
			this.sendOverloadMessage();
		}
	}
	
	
	private void sendOverloadMessage()
	{
		// limit how often an overloaded message can be sent
		long msBetweenLastLog = System.currentTimeMillis() - lastOverloadedLogMessageMsTime;
		if (msBetweenLastLog >= MIN_MS_BETWEEN_OVERLOADED_LOG_MESSAGE)
		{
			lastOverloadedLogMessageMsTime = System.currentTimeMillis();
			
			String message = MinecraftTextFormat.ORANGE + "Distant Horizons overloaded, too many chunks queued for LOD processing. " + MinecraftTextFormat.CLEAR_FORMATTING +
					"\nThis may result in holes in your LODs. " +
					"\nFix: move through the world slower, decrease your vanilla render distance, slow down your world pre-generator (IE Chunky), or increase the Distant Horizons' CPU thread counts. " +
					"\nMax queue count [" + this.maxSize + "] ([" + MAX_UPDATING_CHUNK_COUNT_PER_THREAD_AND_PLAYER + "] per thread+players).";
			
			boolean showWarningInChat = Config.Common.Logging.Warning.showUpdateQueueOverloadedChatWarning.get();
			if (showWarningInChat)
			{
				ClientApi.INSTANCE.queueSlowChatMessage(message);
			}
			
			// Don't log warnings in singleplayer or in hosted LAN since it usually isn't a problem (and if it is it's easy to notice).
			// Servers should always log since being overloaded is harder to notice. 
			EWorldEnvironment environment = SharedApi.getEnvironment();
			if (showWarningInChat || environment == EWorldEnvironment.SERVER_ONLY)
			{
				LOGGER.warn(message);
			}
		}
	}
	
	/** 
	 * Tries to return a cloned chunk wrapper from memory.
	 * Returns null if no chunk is available.
	 * <br><br>
	 * This is done instead of accessing the MC level since
	 * accessing the level often requires running on the render or server
	 * thread, which causes stuttering.
	 */
	@Nullable
	public IChunkWrapper tryGetChunk(DhChunkPos pos)
	{
		IChunkWrapper existingWrapper = this.queuedChunkWrapperByChunkPos.getIfPresent(pos);
		if (existingWrapper == null)
		{
			return null;
		}
	
		return existingWrapper.copy();
	}
	
	//endregion
	
	
	
	//=========//
	// ignores //
	//=========//
	//region
	
	public void addPosToIgnore(DhChunkPos chunkPos) { this.ignoredChunkPosSet.add(chunkPos); }
	public void removePosToIgnore(DhChunkPos chunkPos) { this.ignoredChunkPosSet.remove(chunkPos); }
	
	//endregion
	
	
	
	//===================//
	// update processing //
	//===================//
	//region
	
	private void runQueueingLoop()
	{
		while (!this.closed && !Thread.interrupted())
		{
			try
			{
				this.processQueue();
				
				// Enqueue and wait use the same monitor so a new pre-check cannot miss a wakeup.
				synchronized (this)
				{
					if (this.closed) return;
					if (this.preUpdateQueue.isEmpty())
					{
						long now = System.nanoTime();
						long delay = Math.max(this.updateQueue.nanosUntilReady(now), this.retryDispatchAt - now);
						if (delay > 0L)
							TimeUnit.NANOSECONDS.timedWait(this, Math.min(delay, TimeUnit.MILLISECONDS.toNanos(PROCESS_QUEUE_DELAY_MS)));
					}
				}
				if (this.updateQueuesEmpty()) this.queuedChunkWrapperByChunkPos.cleanUp();
			}
			catch (InterruptedException ignored)
			{
				Thread.currentThread().interrupt();
			}
			catch (Exception e)
			{
				LOGGER.error("Unexpected error in chunk update queueing thread, error: ["+e.getMessage()+"].", e);
			}
		}
	}
	
	public void processQueue()
	{
		// update the center & max size of the queue manager
		int maxUpdateSizeMultiplier;
		if (MC_CLIENT != null && MC_CLIENT.playerExists())
		{
			// Local worlds & multiplayer
			this.setCenter(MC_CLIENT.getPlayerChunkPos());
			maxUpdateSizeMultiplier = MC_CLIENT.clientConnectedToDedicatedServer() ? 1 : MC_SHARED.getPlayerCount();
		}
		else
		{
			// Dedicated servers
			// Also includes spawn chunks since they're likely to be intentionally utilized with updates
			maxUpdateSizeMultiplier = 1 + MC_SHARED.getPlayerCount();
		}
		
		this.maxSize = MAX_UPDATING_CHUNK_COUNT_PER_THREAD_AND_PLAYER
			* Config.Common.MultiThreading.numberOfThreads.get()
			* maxUpdateSizeMultiplier;
		
		
		
		//===============================//
		// update the necessary chunk(s) //
		//===============================//
		
		this.processQueuedChunkPreUpdate();
		this.tryDispatchReadyChunkUpdate();
	}
	
	private void processQueuedChunkPreUpdate()
	{
		ChunkUpdateData preUpdateData = this.popRoutineChunk(this.preUpdateQueue);
		if (preUpdateData == null)
		{
			return;
		}
		
		IDhLevel dhLevel = preUpdateData.dhLevel;
		IChunkWrapper chunkWrapper = preUpdateData.chunkWrapper;
		
		try
		{
			chunkWrapper.createDhHeightMaps();
			// check if this chunk has been converted into an LOD already
			boolean checkChunkHash = !Config.Common.LodBuilding.disableUnchangedChunkCheck.get();
			if (checkChunkHash)
			{
				int oldChunkHash = dhLevel.getChunkHash(chunkWrapper.getChunkPos()); // shouldn't happen on the render thread since it may take a few moments to run
				int newChunkHash = chunkWrapper.getBlockBiomeHashCode();
				
				if (oldChunkHash != 0 && oldChunkHash == newChunkHash)
				{
					// do not update the chunk if the hash is the same
					return;
				}
			}
			
			this.addItemToUpdateQueue(chunkWrapper.getChunkPos(), preUpdateData);
		}
		catch (Exception e)
		{
			LOGGER.error("Unexpected error when pre-updating chunk at pos: [" + chunkWrapper.getChunkPos() + "]", e);
		}
		finally
		{
			this.finishRoutineChunk(chunkWrapper.getChunkPos());
		}
	}

	private synchronized ChunkUpdateData popRoutineChunk(ChunkPosQueue queue)
	{
		if (this.closed || (queue == this.updateQueue && this.retryDispatchAt - System.nanoTime() > 0L)) return null;
		ChunkUpdateData data = queue.popClosest();
		if (data == null) return null;
		DhChunkPos pos = data.chunkWrapper.getChunkPos();
		this.activeRoutineChunks.merge(pos, 1, Integer::sum);
		return data;
	}

	private synchronized void finishRoutineChunk(DhChunkPos pos)
	{
		this.activeRoutineChunks.computeIfPresent(pos, (key, count) -> count == 1 ? null : count - 1);
	}
	
	private void tryDispatchReadyChunkUpdate()
	{
		ChunkUpdateData updateData = this.popRoutineChunk(this.updateQueue);
		if (updateData == null)
		{
			return;
		}
		
		AbstractExecutorService executor = ThreadPoolUtil.getChunkToLodBuilderExecutor();
		if (executor == null)
		{
			this.requeueRoutineChunk(updateData);
			return;
		}
		
		try
		{
			executor.execute(() ->
			{
				try { this.processChunkUpdate(updateData); }
				finally
				{
					this.finishRoutineChunk(updateData.chunkWrapper.getChunkPos());
				}
			});
		}
		catch (RejectedExecutionException ignore)
		{
			this.requeueRoutineChunk(updateData);
		}
	}

	private synchronized void requeueRoutineChunk(ChunkUpdateData data)
	{
		DhChunkPos pos = data.chunkWrapper.getChunkPos();
		if (!this.closed)
		{
			this.retryDispatchAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROCESS_QUEUE_DELAY_MS);
			this.updateQueue.addItem(pos, data);
		}
		this.finishRoutineChunk(pos);
	}
	
	private void processChunkUpdate(ChunkUpdateData updateData)
	{
		IChunkWrapper chunkWrapper = updateData.chunkWrapper;
		IDhLevel dhLevel = updateData.dhLevel;
		ILevelWrapper levelWrapper = dhLevel.getLevelWrapper();
		
		// having a list of the nearby chunks is needed for lighting and beacon generation
		ArrayList<IChunkWrapper> nearbyChunkList = this.tryGetNeighborChunkListForChunk(chunkWrapper);
		
		try
		{
			// sky lighting is populated later at the data source level
			DhLightingEngine.INSTANCE.bakeChunkBlockLighting(chunkWrapper, nearbyChunkList, levelWrapper.hasSkyLight() ? LodUtil.MAX_MC_LIGHT : LodUtil.MIN_MC_LIGHT);
			
			dhLevel.updateBeaconBeamsForChunk(chunkWrapper, nearbyChunkList);
			
			int newChunkHash = chunkWrapper.getBlockBiomeHashCode();
			dhLevel.updateChunkAsync(chunkWrapper, newChunkHash);
		}
		catch (Exception e)
		{
			LOGGER.error("Unexpected error when updating chunk at pos: [" + chunkWrapper.getChunkPos() + "]", e);
		}
	}
	
	private ArrayList<IChunkWrapper> tryGetNeighborChunkListForChunk(IChunkWrapper chunkWrapper)
	{
		// get the neighboring chunk list
		ArrayList<IChunkWrapper> neighborChunkList = new ArrayList<>(9);
		for (int xOffset = -1; xOffset <= 1; xOffset++)
		{
			for (int zOffset = -1; zOffset <= 1; zOffset++)
			{
				if (xOffset == 0 && zOffset == 0)
				{
					// center chunk
					neighborChunkList.add(chunkWrapper);
				}
				else
				{
					// neighboring chunk 
					DhChunkPos neighborPos = new DhChunkPos(chunkWrapper.getChunkPos().getX() + xOffset, chunkWrapper.getChunkPos().getZ() + zOffset);
					IChunkWrapper neighborChunk = this.tryGetChunk(neighborPos);
					if (neighborChunk != null)
					{
						neighborChunkList.add(neighborChunk);
					}
				}
			}
		}
		return neighborChunkList;
	}
	
	//endregion
	
	
	
	//==================//
	// position methods //
	//==================//
	//region
	
	public void setCenter(DhChunkPos newCenter)
	{
		this.updateQueue.setCenter(newCenter);
		this.preUpdateQueue.setCenter(newCenter);
	}
	
	//endregion
	
	
	
	//=========//
	// F3 Menu //
	//=========//
	//region
	
	public String getDebugMenuString()
	{
		String y = MinecraftTextFormat.YELLOW;
		String o = MinecraftTextFormat.ORANGE;
		String cf = MinecraftTextFormat.CLEAR_FORMATTING;
		
		
		String preUpdatingCountStr = F3Screen.NUMBER_FORMAT.format(this.preUpdateQueue.getQueuedCount());
		String updatingCountStr = F3Screen.NUMBER_FORMAT.format(this.updateQueue.getQueuedCount());
		String queuedCountStr = F3Screen.NUMBER_FORMAT.format(this.getQueuedCount());
		
		String maxUpdateCountStr = F3Screen.NUMBER_FORMAT.format(this.maxSize);
		
		return "Queued chunk updates: "+"("+y+preUpdatingCountStr+cf+" + "+o+updatingCountStr+cf+") ["+queuedCountStr+"/"+maxUpdateCountStr+"]";
	}
	
	//endregion
	
	
	
	//================//
	// base overrides //
	//================//
	//region
	
	@Override
	public synchronized void close()
	{
		this.closed = true;
		this.queueingThread.shutdownNow();
		this.clear();
		this.queuedChunkWrapperByChunkPos.invalidateAll();
	}
	
	//endregion
	
	
	
}
