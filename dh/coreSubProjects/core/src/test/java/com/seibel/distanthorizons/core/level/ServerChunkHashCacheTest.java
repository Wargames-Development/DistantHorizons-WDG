package com.seibel.distanthorizons.core.level;

import com.seibel.distanthorizons.core.pos.DhChunkPos;
import com.seibel.distanthorizons.core.sql.dto.ChunkHashDTO;
import com.seibel.distanthorizons.core.sql.repo.ChunkHashRepo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;

import static org.junit.Assert.*;

public class ServerChunkHashCacheTest
{
	@Rule public TemporaryFolder folder = new TemporaryFolder();

	@Test public void obsoleteReadCannotSkipARebuildOrRepopulateTheCache() throws Exception
	{
		DhChunkPos pos = new DhChunkPos(1, 2);
		ServerChunkHashCache[] cache = new ServerChunkHashCache[1];
		try (ChunkHashRepo repo = new ChunkHashRepo("jdbc:sqlite", folder.newFile("race.sqlite"))
		{
			@Override public int[] readHashPage(int x, int z)
			{
				int[] values = super.readHashPage(x, z);
				if (values[17] == 42)
				{
					save(new ChunkHashDTO(pos, 43));
					cache[0].invalidate(Collections.singleton(pos));
				}
				return values;
			}
		})
		{
			repo.save(new ChunkHashDTO(pos, 42));
			cache[0] = new ServerChunkHashCache(repo);
			assertEquals(0, cache[0].get(pos));
			assertEquals(43, cache[0].get(pos));
		}
	}

	@Test public void neighboringLookupsReuseOneReadAndWritesInvalidateTheWholePage() throws Exception
	{
		int[] reads = {0};
		try (ChunkHashRepo repo = new ChunkHashRepo("jdbc:sqlite", folder.newFile("hashes.sqlite"))
		{
			@Override public int[] readHashPage(int x, int z)
			{
				reads[0]++;
				return super.readHashPage(x, z);
			}
		})
		{
			ServerChunkHashCache cache = new ServerChunkHashCache(repo);
			DhChunkPos corner = new DhChunkPos(-8, -8);
			DhChunkPos edge = new DhChunkPos(-1, -1);
			DhChunkPos outside = new DhChunkPos(0, -1);
			repo.save(new ChunkHashDTO(corner, 71));
			repo.save(new ChunkHashDTO(edge, -201));
			repo.save(new ChunkHashDTO(outside, 999));
			assertEquals(71, cache.get(corner));
			assertEquals(-201, cache.get(edge));
			assertEquals(0, cache.get(new DhChunkPos(-2, -4)));
			assertEquals(1, reads[0]);
			assertEquals(999, cache.get(outside));
			repo.save(new ChunkHashDTO(edge, 62));
			cache.invalidate(Collections.singleton(edge));
			assertEquals(62, cache.get(edge));
			assertEquals(71, cache.get(corner));
			assertEquals(999, cache.get(outside));
			assertEquals(3, reads[0]);
			cache.close();
			assertEquals(0, cache.get(edge));
			assertEquals(3, reads[0]);
		}
	}
}
