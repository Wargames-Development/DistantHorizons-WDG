package com.seibel.distanthorizons.core.api.internal.chunkUpdating;

import com.seibel.distanthorizons.core.pos.DhChunkPos;
import org.junit.Test;

import static org.junit.Assert.*;

public class ChunkPosQueueTest
{
	@Test public void waitingNearChunkDoesNotBlockReadyWork()
	{
		ChunkPosQueue queue = new ChunkPosQueue(250_000_000L);
		ChunkUpdateData far = new ChunkUpdateData(null, null, 100L);
		DhChunkPos nearPos = new DhChunkPos(1, 0);
		queue.addItem(new DhChunkPos(8, 0), far);
		ChunkUpdateData near = new ChunkUpdateData(null, null, 200L);
		queue.addItem(nearPos, near);
		queue.addItem(nearPos, far);
		long firstDue = far.firstQueuedNanoTime + 250_000_000L;
		assertEquals(1L, queue.nanosUntilReady(firstDue - 1));
		assertNull(queue.popClosest(firstDue - 1));
		assertEquals(2, queue.getQueuedCount());
		assertSame(far, queue.popClosest(firstDue));
		assertSame(near, queue.popClosest(near.firstQueuedNanoTime + 250_000_000L));
		assertTrue(queue.isEmpty());
	}

	@Test public void evictionRemovalAndRecenterIncludeWaitingChunks()
	{
		ChunkPosQueue queue = new ChunkPosQueue(100L);
		ChunkUpdateData left = new ChunkUpdateData(null, null);
		ChunkUpdateData right = new ChunkUpdateData(null, null);
		ChunkUpdateData far = new ChunkUpdateData(null, null);
		queue.addItem(new DhChunkPos(-1, 0), left);
		queue.addItem(new DhChunkPos(1, 0), right);
		queue.addItem(new DhChunkPos(9, 0), far);
		assertSame(far, queue.popFurthest());
		queue.setCenter(new DhChunkPos(2, 0));
		assertSame(right, queue.popClosest(far.firstQueuedNanoTime + 100L));
		queue.remove(new DhChunkPos(-1, 0));
		queue.addItem(new DhChunkPos(9, 0), far);
		queue.remove(new DhChunkPos(9, 0));
		assertNull(queue.popClosest(far.firstQueuedNanoTime + 100L));
		assertNull(queue.popFurthest());
		assertEquals(Long.MAX_VALUE, queue.nanosUntilReady(System.nanoTime()));
	}

	@Test public void prechecksRemainImmediateAndKeepEqualDistances()
	{
		ChunkPosQueue queue = new ChunkPosQueue();
		queue.addItem(new DhChunkPos(1, 0), new ChunkUpdateData(null, null));
		queue.addItem(new DhChunkPos(0, 1), new ChunkUpdateData(null, null));
		assertNotNull(queue.popClosest());
		assertNotNull(queue.popFurthest());
		assertTrue(queue.isEmpty());
		queue.addItem(new DhChunkPos(0, 0), new ChunkUpdateData(null, null));
		queue.clear();
		assertNull(queue.popClosest());
	}
}
