"""Provision only the ignored development test directory. Never changes the source server."""
from pathlib import Path
import argparse
import shutil
import zipfile
from fixture import export

ROOT=Path(__file__).resolve().parents[1]
RUN=ROOT/'run'
LOCAL=ROOT/'local'
SERVER="""server-ip=127.0.0.1
server-port=0
online-mode=false
max-players=0
enable-query=false
enable-rcon=false
level-type=minecraft:flat
generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}
generate-structures=false
view-distance=3
simulation-distance=3
max-tick-time=120000
pause-when-empty-seconds=-1
spawn-protection=0
difficulty=peaceful
motd=Isolated machine test
"""


def main():
    parser=argparse.ArgumentParser()
    for k in ('bed','ilm','carpet'):
        parser.add_argument('--'+k,type=Path,required=True)
    parser.add_argument('--tis',type=Path)
    args=parser.parse_args()
    RUN.mkdir(exist_ok=True)
    flag=RUN/'isolated-test.flag'
    properties=RUN/'server.properties'
    if not flag.exists() and (properties.exists() or (RUN/'world').exists()):
        raise SystemExit('Refusing to overwrite an existing environment. Use a separate checkout.')
    if not properties.exists():
        properties.write_text(SERVER,encoding='ascii')
    for source,target in [(args.bed,'bed.nbt'),(args.ilm,'ilm.nbt')]:
        export(source,RUN/target,[])
    (LOCAL/'mods').mkdir(parents=True,exist_ok=True)
    shutil.copyfile(args.carpet,LOCAL/'mods'/'carpet.jar')
    if args.tis:
        tis=LOCAL/'tis'
        tis.mkdir(exist_ok=True)
        shutil.copyfile(args.tis,tis/'tis.jar')
        with zipfile.ZipFile(args.tis) as z:
            for name in z.namelist():
                if name.startswith('META-INF/jars/') and name.endswith('.jar'):
                    (tis/Path(name).name).write_bytes(z.read(name))
    flag.touch()


if __name__=='__main__':
    main()
