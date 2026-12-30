"""Decode local Litematica regions into sparse test-only palettes (nbtlib + numpy)."""
import sys
from pathlib import Path
import numpy as np
import nbtlib as nbt

def xyz(v):
    return tuple(int(v[k]) for k in 'xyz')

def regions(path, keys=()):
    for name,r in nbt.load(path)['Regions'].items():
        if keys and name not in keys:
            continue
        pos=xyz(r['Position'])
        size=xyz(r['Size'])
        dx,dy,dz=map(abs,size)
        off=tuple(o+min(i+1,0) for o,i in zip(pos,size))
        palette=r['BlockStatePalette']
        bits=max(2,(len(palette)-1).bit_length())
        words=np.append(np.asarray(r['BlockStates'],dtype=np.uint64),np.uint64(0))
        index=np.arange(dx*dy*dz,dtype=np.uint64)*bits
        w,b=index//64,index%64
        ids=((words[w]>>b)|(words[w+1]<<(64-b)))&((1<<bits)-1)
        for index in np.flatnonzero(ids):
            y,k=divmod(int(index),dx*dz)
            z,x=divmod(k,dx)
            yield (off[0]+x,off[1]+y,off[2]+z),palette[int(ids[index])]

def export(path, out, keys):
    blocks=dict(regions(path,keys))
    palette={}
    rows=[]
    for xyz,state in blocks.items():
        assert state['Name'] not in ('minecraft:command_block','minecraft:chain_command_block','minecraft:repeating_command_block')
        idx=palette.setdefault(state.snbt(),(len(palette),state))[0]
        rows.extend((*xyz,idx))
    nbt.File({'palette':nbt.List[nbt.Compound]([x[1] for x in palette.values()]),'rows':nbt.IntArray(rows)}).save(out,gzipped=True)
    print(out,len(blocks))

if __name__=='__main__':
    export(Path(sys.argv[1]),Path(sys.argv[2]),sys.argv[3:])
