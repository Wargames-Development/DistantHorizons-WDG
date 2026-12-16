package com.seibel.distanthorizons.core.level;

import com.seibel.distanthorizons.core.pos.DhChunkPos;
import com.seibel.distanthorizons.core.sql.repo.ChunkHashRepo;

import java.util.LinkedHashMap;

/** Per-level cache of persisted comparison hashes, never a substitute for checking current terrain. */
final class ServerChunkHashCache
{
	private static final int MAX_PAGES = 256;
	private final LinkedHashMap<DhChunkPos, int[]> pages = new LinkedHashMap<>(MAX_PAGES, 0.75F, true);
	private final ChunkHashRepo repo;
	private long revision;
	private boolean closed;

	ServerChunkHashCache(ChunkHashRepo repo) { this.repo = repo; }

	private static DhChunkPos origin(DhChunkPos pos)
	{
		return new DhChunkPos(pos.getX() & ~7, pos.getZ() & ~7);
	}

	int get(DhChunkPos pos)
	{
		DhChunkPos key = origin(pos);
		int offset = (pos.getZ() & 7) * 8 + (pos.getX() & 7);
		long before;
		synchronized (this)
		{
			if (closed) return 0;
			int[] cached = pages.get(key);
			if (cached != null) return cached[offset];
			before = revision;
		}

		int[] hashes = repo.readHashPage(key.getX(), key.getZ());
		if (hashes == null) return 0;
		synchronized (this)
		{
			// Never authorize reuse from a page fetched across an invalidation.
			if (closed || revision != before) return 0;
			if (pages.size() >= MAX_PAGES) pages.remove(pages.keySet().iterator().next());
			pages.put(key, hashes);
			return hashes[offset];
		}
	}

	synchronized void invalidate(Iterable<DhChunkPos> written)
	{
		revision++;
		for (DhChunkPos pos : written) pages.remove(origin(pos));
	}

	synchronized void close()
	{
		closed = true;
		pages.clear();
	}
}
