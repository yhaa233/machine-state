package dev.machinestate;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import java.util.*;

record Region(BlockPos lo, BlockPos hi) {
    static final int MAX_SIDE = 4096;
    static final long MAX_BLOCKS = 268_435_456L; // 256 Mi blocks * 4 bytes = 1 GiB raw block array

    Region {
        long volume = 1;
        for (int d : new int[]{hi.getX()-lo.getX(),hi.getY()-lo.getY(),hi.getZ()-lo.getZ()}) {
            if (d<0 || d>=MAX_SIDE || (volume*=d+1)>MAX_BLOCKS)
                throw new IllegalArgumentException("Invalid bounds or exceeds 1 GiB region limit (max " + MAX_BLOCKS + " blocks, side <= " + MAX_SIDE + ")");
        }
    }

    BoundingBox box() { return BoundingBox.fromCorners(lo,hi); }
    boolean contains(BlockPos p) {
        return p.getX()>=lo.getX() && p.getX()<=hi.getX() &&
               p.getY()>=lo.getY() && p.getY()<=hi.getY() &&
               p.getZ()>=lo.getZ() && p.getZ()<=hi.getZ();
    }
    int volume() { return box().getXSpan()*box().getYSpan()*box().getZSpan(); }
    int indexOf(BlockPos p) {
        int xSpan = hi.getX() - lo.getX() + 1;
        int ySpan = hi.getY() - lo.getY() + 1;
        return (p.getX() - lo.getX()) + (p.getY() - lo.getY()) * xSpan + (p.getZ() - lo.getZ()) * xSpan * ySpan;
    }
    Iterable<BlockPos> positions() { return BlockPos.betweenClosed(lo,hi); }
    List<LevelChunk> loaded(ServerLevel world) {
        if (!world.isInWorldBounds(lo) || !world.isInWorldBounds(hi))
            throw new IllegalArgumentException("Outside world");
        List<LevelChunk> chunks=new ArrayList<>();
        for(int x=lo.getX()>>4;x<=hi.getX()>>4;x++)
            for(int z=lo.getZ()>>4;z<=hi.getZ()>>4;z++) {
                var c=world.getChunkSource().getChunkNow(x,z);
                if(c==null || !world.areEntitiesLoaded(ChunkPos.asLong(x,z)))
                    throw new IllegalStateException("Chunk or entity data not loaded: "+x+","+z);
                chunks.add(c);
            }
        return chunks;
    }
}
