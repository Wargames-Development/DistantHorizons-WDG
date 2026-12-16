package com.seibel.distanthorizons.core.api.internal.chunkUpdating;

import com.seibel.distanthorizons.core.pos.DhChunkPos;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

/** Keep waiting positions eligible for eviction but out of nearest-ready selection. */
public class ChunkPosQueue
{
	private final long delayNanos;
	private final Map<DhChunkPos, ChunkUpdateData> entries = new HashMap<>();
	private DhChunkPos center = new DhChunkPos(0, 0);
	private final Comparator<DhChunkPos> coordinates = Comparator.comparingInt(DhChunkPos::getX)
			.thenComparingInt(DhChunkPos::getZ);
	private final Comparator<DhChunkPos> distance = Comparator
			.comparingDouble((DhChunkPos pos) -> pos.squaredDistance(this.center)).thenComparing(coordinates);
	private final NavigableSet<DhChunkPos> byDistance = new TreeSet<>(distance);
	private final NavigableSet<DhChunkPos> ready;
	// A timestamp is immutable for as long as its position is indexed.
	private final NavigableSet<DhChunkPos> waiting = new TreeSet<>(Comparator
			.comparingLong((DhChunkPos pos) -> entries.get(pos).firstQueuedNanoTime).thenComparing(coordinates));

	public ChunkPosQueue() { this(0L); }

	ChunkPosQueue(long delayNanos)
	{
		this.delayNanos = delayNanos;
		this.ready = delayNanos == 0L ? byDistance : new TreeSet<>(distance);
	}

	public synchronized boolean contains(DhChunkPos pos) { return entries.containsKey(pos); }
	public synchronized int getQueuedCount() { return entries.size(); }
	public synchronized boolean isEmpty() { return entries.isEmpty(); }

	public synchronized void clear()
	{
		waiting.clear();
		ready.clear();
		byDistance.clear();
		entries.clear();
	}

	public synchronized void addItem(DhChunkPos pos, ChunkUpdateData updateData)
	{
		if (entries.putIfAbsent(pos, updateData) != null) return;
		byDistance.add(pos);
		if (delayNanos != 0L) waiting.add(pos);
	}

	public synchronized void remove(DhChunkPos pos)
	{
		if (!entries.containsKey(pos)) return;
		if (!waiting.remove(pos)) ready.remove(pos);
		if (ready != byDistance) byDistance.remove(pos);
		entries.remove(pos);
	}

	public synchronized void setCenter(DhChunkPos newCenter)
	{
		if (newCenter.equals(center)) return;
		center = newCenter;
		ready.clear();
		byDistance.clear();
		for (DhChunkPos pos : entries.keySet())
		{
			byDistance.add(pos);
			if (ready != byDistance && !waiting.contains(pos)) ready.add(pos);
		}
	}

	synchronized long nanosUntilReady(long now)
	{
		if (!ready.isEmpty()) return 0L;
		if (waiting.isEmpty()) return Long.MAX_VALUE;
		return Math.max(0L, delayNanos - (now - entries.get(waiting.first()).firstQueuedNanoTime));
	}

	@Nullable
	public ChunkUpdateData popClosest() { return popClosest(System.nanoTime()); }

	@Nullable
	synchronized ChunkUpdateData popClosest(long now)
	{
		while (!waiting.isEmpty() && now - entries.get(waiting.first()).firstQueuedNanoTime >= delayNanos)
		{
			ready.add(waiting.pollFirst());
		}
		DhChunkPos pos = ready.pollFirst();
		if (pos == null) return null;
		if (ready != byDistance) byDistance.remove(pos);
		return entries.remove(pos);
	}

	@Nullable
	public synchronized ChunkUpdateData popFurthest()
	{
		DhChunkPos pos = byDistance.pollLast();
		if (pos == null) return null;
		if (ready != byDistance && !waiting.remove(pos)) ready.remove(pos);
		return entries.remove(pos);
	}
}
