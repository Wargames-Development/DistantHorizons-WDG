package com.seibel.distanthorizons.forge17;

import com.seibel.distanthorizons.common.backports.FakeBlockState;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.core.generation.AdjacentChunkHolder;
import com.seibel.distanthorizons.core.pos.DhChunkPos;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPos;
import com.seibel.distanthorizons.core.sql.dto.BeaconBeamDTO;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Captures one ready chunk on the server thread without retaining its live storage. */
final class ServerChunkSnapshot extends ChunkWrapper
{
	private static final int MAX_CAPTURE_HEIGHT = 512;
	private static final int MAX_CAPTURE_BEACONS = 64;

	private final ILevelWrapper level;
	private final Terrain terrain;
	private List<BeaconBeamDTO> beacons;

	static ServerChunkSnapshot capture(Chunk source, ILevelWrapper level, Function<DhChunkPos, Chunk> loadedNeighbor)
	{
		int height = Math.min(source.worldObj.getHeight(), source.getBlockStorageArray().length * 16);
		if (height <= 0 || height > MAX_CAPTURE_HEIGHT) return null;

		ArrayList<DhBlockPos> beaconPositions = new ArrayList<>();
		Terrain terrain = new Terrain(source, height, beaconPositions);
		if (beaconPositions.size() > MAX_CAPTURE_BEACONS) return null;

		ServerChunkSnapshot snapshot = new ServerChunkSnapshot(new DhChunkPos(source.xPosition, source.zPosition),
			level, terrain, Collections.emptyList());
		if (!beaconPositions.isEmpty())
		{
			snapshot.beacons = snapshot.captureBeacons(beaconPositions, loadedNeighbor);
		}
		return snapshot;
	}

	private ServerChunkSnapshot(DhChunkPos pos, ILevelWrapper level, Terrain terrain, List<BeaconBeamDTO> beacons)
	{
		super(pos, level, terrain.biomes);
		this.level = level;
		this.terrain = terrain;
		this.beacons = beacons;
		this.setIsDhBlockLightCorrect(true);
	}

	private List<BeaconBeamDTO> captureBeacons(List<DhBlockPos> positions, Function<DhChunkPos, Chunk> loadedNeighbor)
	{
		// The normal beacon check can inspect a base that crosses a chunk boundary.
		// Evaluate it here, where live neighboring chunks can still be read safely.
		AdjacentChunkHolder neighbors = new AdjacentChunkHolder(this);
		Set<DhChunkPos> checked = new HashSet<>();
		checked.add(this.getChunkPos());
		ArrayList<BeaconBeamDTO> beams = new ArrayList<>();
		for (DhBlockPos pos : positions)
		{
			for (int offsetX = -1; offsetX <= 1; offsetX += 2)
			{
				for (int offsetZ = -1; offsetZ <= 1; offsetZ += 2)
				{
					DhChunkPos adjacent = new DhChunkPos((pos.getX() + offsetX) >> 4, (pos.getZ() + offsetZ) >> 4);
					if (!checked.add(adjacent)) continue;
					Chunk neighbor = loadedNeighbor.apply(adjacent);
					if (neighbor != null) neighbors.add(new ChunkWrapper(neighbor, this.level));
				}
			}
			Color color = IChunkWrapper.getBeaconColor(pos, neighbors);
			if (color != null) beams.add(new BeaconBeamDTO(pos, color));
		}
		return Collections.unmodifiableList(beams);
	}

	@Override
	public List<BeaconBeamDTO> getAllActiveBeacons(ArrayList<IChunkWrapper> neighbors) { return this.beacons; }

	// The inherited getHeight() reads the live chunk, which snapshots never retain.
	@Override
	public int getHeight() { return this.terrain.height; }

	@Override
	public int getExclusiveMaxBuildHeight() { return this.terrain.height; }

	@Override
	public int getMinNonEmptyHeight() { return this.terrain.minNonEmpty; }

	@Override
	public int getMaxNonEmptyHeight() { return this.terrain.maxNonEmpty; }

	@Override
	protected int getLegacyHeight(int x, int z) { return this.terrain.heights[(z << 4) | x]; }

	@Override
	protected Block getLegacyBlock(int x, int y, int z)
	{
		if (y < 0 || y >= this.terrain.height) return Blocks.air;
		Block[] blocks = this.terrain.blocks[y >> 4];
		return blocks == null ? Blocks.air : blocks[sectionCell(x, y, z)];
	}

	@Override
	protected int getLegacyBlockMetadata(int x, int y, int z)
	{
		if (y < 0 || y >= this.terrain.height) return 0;
		int[] metadata = this.terrain.metadata[y >> 4];
		return metadata == null ? 0 : metadata[sectionCell(x, y, z)];
	}

	private static int sectionCell(int x, int y, int z) { return ((y & 15) << 8) | (z << 4) | x; }

	@Override
	public int getDhBlockLight(int x, int y, int z)
	{
		this.throwIndexOutOfBoundsIfRelativePosOutsideChunkBounds(x, y, z);
		// Copy the server's block light, including light from across loaded chunk borders.
		NibbleArray light = y >= 0 && y < this.terrain.height ? this.terrain.light[y >> 4] : null;
		return light == null ? 0 : light.get(x, y & 15, z);
	}

	@Override
	public ArrayList<DhBlockPos> getWorldBlockLightPosList()
	{
		ArrayList<DhBlockPos> positions = new ArrayList<>();
		for (int section = 0; section < this.terrain.blocks.length; section++)
		{
			Block[] blocks = this.terrain.blocks[section];
			if (blocks == null) continue;
			for (int index = 0; index < blocks.length; index++)
			{
				if (FakeBlockState.getLightEmission(blocks[index], this.terrain.metadata[section][index]) <= 0) continue;
				positions.add(new DhBlockPos(this.getMinBlockX() + (index & 15),
					(section << 4) + (index >> 8), this.getMinBlockZ() + ((index >> 4) & 15)));
			}
		}
		return positions;
	}

	@Override
	public ServerChunkSnapshot copy() { return this.copyWithLevel(this.level); }

	@Override
	public ServerChunkSnapshot copyWithLevel(ILevelWrapper level)
	{ return new ServerChunkSnapshot(this.getChunkPos(), level, this.terrain, this.beacons); }

	@Override
	public String toString() { return "ServerChunkSnapshot" + this.getChunkPos(); }

	private static final class Terrain
	{
		final int height;
		final int[] heights;
		final BiomeGenBase[] biomes;
		final Block[][] blocks;
		final int[][] metadata;
		final NibbleArray[] light;
		final int minNonEmpty;
		final int maxNonEmpty;

		Terrain(Chunk source, int height, List<DhBlockPos> beaconPositions)
		{
			this.height = height;
			this.heights = source.heightMap.clone();
			this.biomes = fillBiomeMap(source);
			int sections = (height + 15) >> 4;
			this.blocks = new Block[sections][];
			this.metadata = new int[sections][];
			this.light = new NibbleArray[sections];
			int first = -1;
			int last = -1;
			ExtendedBlockStorage[] sourceSections = source.getBlockStorageArray();
			for (int sectionIndex = 0; sectionIndex < sections; sectionIndex++)
			{
				ExtendedBlockStorage section = sourceSections[sectionIndex];
				if (section == null) continue;
				this.light[sectionIndex] = new NibbleArray(section.getBlocklightArray().data.clone(), 4);
				if (section.isEmpty()) continue;

				if (first < 0) first = sectionIndex;
				last = sectionIndex;
				Block[] sectionBlocks = this.blocks[sectionIndex] = new Block[4096];
				int[] sectionMetadata = this.metadata[sectionIndex] = new int[4096];
				for (int index = 0; index < sectionBlocks.length; index++)
				{
					int x = index & 15;
					int z = (index >> 4) & 15;
					int y = index >> 8;
					// Read through the storage API to preserve extended IDs and metadata.
					Block block = section.getBlockByExtId(x, y, z);
					sectionBlocks[index] = block;
					sectionMetadata[index] = section.getExtBlockMetadata(x, y, z);
					if (block == Blocks.beacon && beaconPositions.size() <= MAX_CAPTURE_BEACONS)
					{
						beaconPositions.add(new DhBlockPos((source.xPosition << 4) + x,
							(sectionIndex << 4) + y, (source.zPosition << 4) + z));
					}
				}
			}
			this.minNonEmpty = first < 0 ? 0 : first << 4;
			this.maxNonEmpty = last < 0 ? 16 : (last + 1) << 4;
		}
	}
}
