package com.seibel.distanthorizons.core.api.internal.chunkUpdating;

import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;

public class ChunkUpdateData
{
	public IChunkWrapper chunkWrapper;
	public IDhLevel dhLevel;
	public final long firstQueuedNanoTime;
	
	
	public ChunkUpdateData(IChunkWrapper chunkWrapper, IDhLevel dhLevel)
	{
		this(chunkWrapper, dhLevel, System.nanoTime());
	}

	ChunkUpdateData(IChunkWrapper chunkWrapper, IDhLevel dhLevel, long firstQueuedNanoTime)
	{
		this.chunkWrapper = chunkWrapper;
		this.dhLevel = dhLevel;
		this.firstQueuedNanoTime = firstQueuedNanoTime;
	}
}
