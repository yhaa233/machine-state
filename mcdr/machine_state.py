# Copyright (c) 2026 yhaa233
# SPDX-License-Identifier: LicenseRef-MITNC-1.0
"""MCDR bridge for Machine State (1.21.11 Fabric), with CommandSuggest & CB-style UI."""
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import threading
import time
import uuid
import zlib
from mcdreforged.api.all import (
    GreedyText,
    Integer,
    Literal,
    PermissionLevel,
    RAction,
    RColor,
    RStyle,
    RText,
    RTextList,
    Text,
    UnknownArgument,
    UnknownCommand,
)

PLUGIN_METADATA = {
    'id': 'machine_state',
    'version': '0.6.2-alpha',
    'author': 'yhaa233',
    'name': 'Machine State',
    'dependencies': {'mcdreforged': '>=2.12.0'},
}

MCDR_LEVEL_NAMES = {
    'guest': 0,
    'user': 1,
    'helper': 2,
    'admin': 3,
    'owner': 4,
}
MCDR_LEVEL_LABELS = {0: 'guest', 1: 'user', 2: 'helper', 3: 'admin', 4: 'owner'}
DEFAULT_PERMISSION_CONFIG = {
    'basic_mcdr_level': 0,
    'admin_mcdr_level': 3,
    'allow_mc_op': True,
    'mc_op_level': 2,
    'basic_commands': ['help', 'wand', 'jmake', 'pmake'],
    'admin_commands': [
        'auto',
        'make', 'amake',
        'list', 'listj', 'listu', 'lista',
        'showg', 'showj', 'showu', 'showa',
        'back', 'backg', 'backj', 'backu', 'backa',
        'del', 'delg', 'delj', 'delu', 'dela',
        'delp', 'delgp', 'deljp', 'delap',
        'confirm', 'abort',
        'inspect', 'restore',
    ],
}
DEFAULT_CONFIG = {'permissions': DEFAULT_PERMISSION_CONFIG}
NAME_RE = re.compile(r'[A-Za-z0-9_-]{1,48}')
PLAYER_RE = re.compile(r'[A-Za-z0-9_]{1,32}')
SHA256_RE = re.compile(r'[0-9a-f]{64}')
AFLUSH_OK_RE = re.compile(r'AFLUSH_OK\s+token=([A-Za-z0-9_-]+)\s+tick=(\d+)\s+world=(.+)$')
AFLUSH_FAIL_RE = re.compile(r'AFLUSH_FAIL\s+token=([A-Za-z0-9_-]+)(?:\s+(.*))?$')
COORD_MIN = -30_000_000
COORD_MAX = 30_000_000

PAGE_SIZE = 8
CONFIRM_TIMEOUT_SECONDS = 60.0
COUNTDOWN_SECONDS = 10
AUTO_NOTICE_SECONDS = 10
FLUSH_TIMEOUT_SECONDS = 120.0
BLOB_IO_CHUNK_SIZE = 1024 * 1024  # 1 MiB streaming buffer
BLOB_COMPRESS_LEVEL = 3

DIM_MAP = {
    '0': 'overworld',
    '-1': 'the_nether',
    '1': 'the_end',
    'overworld': 'overworld',
    'the_nether': 'the_nether',
    'the_end': 'the_end',
}
DIM_LABELS = {
    'minecraft:overworld': '主世界(0)',
    'overworld': '主世界(0)',
    'minecraft:the_nether': '下界(-1)',
    'the_nether': '下界(-1)',
    'minecraft:the_end': '末地(1)',
    'the_end': '末地(1)',
}
WAND_ACTIONS = ('toggle', 'on', 'off', 'clear', 'info')

HELP = (
    '=== Machine State 使用帮助 ===\n'
    '!!ms pmake <x1> <z1> <x2> <z2> in <dim> <name>  区域备份 (0主世界/-1下界/1末地)\n'
    '!!ms make <name>         全局增量备份（含无人和弱加载区块，按内容去重）\n'
    '!!ms amake <name>        完全增量备份（备份全部世界与玩家数据，去重存储）\n'
    '!!ms jmake <name>        在当前维度备份粘液球选区（左键点1 / 右键点2）\n'
    '!!ms wand [on|off|clear|info]  开关/清空/查看粘液球选区\n'
    '!!ms list [页码]          查看全局备份列表（支持点击回档/删除）\n'
    '!!ms listj [页码]         查看区域备份列表（支持点击回档/删除）\n'
    '!!ms listu [页码]         查看自动 Undo（区域和全局）\n'
    '!!ms backu / showu / delu <名称>  回档、查看或删除 Undo\n'
    '!!ms lista [页码]         查看完全备份列表（支持点击回档/删除）\n'
    '!!ms back <注释>          回档指定注释的备份（需 confirm + 10秒倒计时）\n'
    '!!ms backg / backj / backa <注释>  明确指定回档全局 / 区域 / 完全备份（backa 将重启服）\n'
    '!!ms del / delg / delj / dela <注释>  删除备份（需 confirm 确认）\n'
    '!!ms confirm / abort      确认或取消当前回档/删除操作\n'
    '!!ms help                 查看本帮助'
)

_server_working_dir = Path('server')
_catalog_root = _server_working_dir / 'machine-state'
_state_lock = threading.Lock()
_ops_cache_lock = threading.Lock()
_ops_cache_key = None  # (path_str, mtime_ns, size)
_ops_cache_map = {}  # lower(player_name) -> int op level
_perm_config = DEFAULT_PERMISSION_CONFIG
_pending_op = None  # dict: action, kind, name, created_at, caller, owner, expires_at
_countdown_abort = None  # threading.Event while 10s rollback countdown is active
_countdown_meta = None
_active_all_op = None  # e.g. 'amake 1' / 'backa 1' / 'dela 1'
_flush_state = None  # dict while waiting for server flush before amake


def _parse_level(value, *, op=False):
    if isinstance(value, str):
        value = value.strip().lower()
        if not op and value in MCDR_LEVEL_NAMES:
            return MCDR_LEVEL_NAMES[value]
        if value.isdecimal():
            value = int(value)
    if type(value) is not int or not (int(op) <= value <= 4):
        raise ValueError(f'无效权限等级 {value!r}')
    return value


def _parse_cmd_list(value):
    if not isinstance(value, list) or not all(isinstance(k, str) and k.strip() for k in value):
        raise ValueError('命令权限列表必须由非空字符串组成')
    return {k.strip().lower() for k in value}


def set_permission_config(raw=None):
    global _perm_config
    src = DEFAULT_CONFIG if raw is None else raw
    if isinstance(src, dict):
        src = src.get('permissions', src)
    if not isinstance(src, dict):
        raise ValueError('permissions 必须是 JSON 对象')
    cfg = {**DEFAULT_PERMISSION_CONFIG, **src}
    if not isinstance(cfg['allow_mc_op'], bool):
        raise ValueError('allow_mc_op 必须是 true 或 false')
    # Only explicitly listed basic commands are public. An explicit admin rule wins.
    basic = _parse_cmd_list(cfg['basic_commands'])
    admin = _parse_cmd_list(src.get('admin_commands', []))
    _perm_config = {
        'basic_mcdr_level': _parse_level(cfg['basic_mcdr_level']),
        'admin_mcdr_level': _parse_level(cfg['admin_mcdr_level']),
        'allow_mc_op': cfg['allow_mc_op'],
        'mc_op_level': _parse_level(cfg['mc_op_level'], op=True),
        'basic_commands': basic - admin,
    }
    return _perm_config


def get_mc_op_level(player):
    global _ops_cache_key, _ops_cache_map
    if not player or not isinstance(player, str):
        return 0
    ops_path = _server_working_dir / 'ops.json'
    try:
        st = ops_path.stat()
    except OSError:
        with _ops_cache_lock:
            _ops_cache_key = None
            _ops_cache_map = {}
        return 0
    key = (str(ops_path), st.st_mtime_ns, st.st_size)
    with _ops_cache_lock:
        if _ops_cache_key == key:
            return _ops_cache_map.get(player.lower(), 0)
    parsed = {}
    try:
        entries = json.loads(ops_path.read_text(encoding='utf-8'))
        if isinstance(entries, list):
            for entry in entries:
                if not isinstance(entry, dict):
                    continue
                name = entry.get('name')
                if isinstance(name, str) and name:
                    level = entry.get('level')
                    if type(level) is int and 1 <= level <= 4:
                        parsed[name.lower()] = level
    except Exception:
        parsed = {}
    with _ops_cache_lock:
        _ops_cache_key = key
        _ops_cache_map = parsed
        return _ops_cache_map.get(player.lower(), 0)


def set_catalog_root(path):
    global _catalog_root
    _catalog_root = Path(path)


def set_server_working_dir(path):
    global _server_working_dir, _ops_cache_key, _ops_cache_map
    _server_working_dir = Path(path)
    with _ops_cache_lock:
        _ops_cache_key = None
        _ops_cache_map = {}


def reset_runtime_state():
    global _pending_op, _countdown_abort, _countdown_meta, _active_all_op, _flush_state, _notify_enabled, _ops_cache_key, _ops_cache_map
    _worker_stop.set()
    _worker_wake.set()
    set_permission_config(None)
    with _ops_cache_lock:
        _ops_cache_key = None
        _ops_cache_map = {}
    with _jobs_lock:
        _jobs.clear()
        _notice_until.clear()
        _wand_requests.clear()
        _notify_enabled = True
    with _state_lock:
        for signal, _ in _replies.values():
            signal.set()
        _replies.clear()
        _pending_op = None
        if _countdown_abort is not None:
            _countdown_abort.set()
        _countdown_abort = None
        _countdown_meta = None
        _active_all_op = None
        if _flush_state is not None:
            _flush_state['error'] = '插件已重置'
            _flush_state['event'].set()
            _flush_state['vanilla_saved'].set()
        _flush_state = None


def build_help_message(source=None):
    def cmd_line(cmd, desc):
        return RTextList(
            RText(cmd, RColor.aqua).h('点击填充命令').c(RAction.suggest_command, cmd),
            RText('  ' + desc + '\n', RColor.gray),
        )

    examples = [
        ('wand', '开关粘液球选区模式，也可用 on / off / clear / info'),
        ('jmake 1', '在当前维度创建覆盖粘液球选区的区域备份 1（左键点1 / 右键点2）'),
        ('pmake 0 0 63 63 in 0 1', '在主世界(0)的 (0,0)-(63,63) 创建区域备份 1（-1下界 / 1末地）'),
        ('make 1', '全局增量备份 1（覆盖所有已加载完整区块，包括无人和弱加载区块）'),
        ('amake 1', '完全增量备份 1（包含全部世界与玩家数据，按内容去重）'),
        ('auto notify', '查看自动备份广播，使用 on/off 开关全服提示'),
        ('auto help', '设置自动备份、过期清理和查看单独的自动列表'),
        ('delp 1-15', '按槽位同时删除三类手动备份，限定类型用 delgp、delj、dela'),
        ('list', '查看全局备份列表（含创建时间、点击回档与删除）'),
        ('listj', '查看区域备份列表（含创建时间、点击回档与删除）'),
        ('listu', '查看区域和全局回档前的 Undo（支持回档、详情和删除）'),
        ('lista', '查看完全备份列表（含创建时间、点击回档与删除）'),
        ('back 1', '回档注释为 1 的备份（需 confirm 确认与 10 秒倒计时）'),
        ('backa 1', '回档完全备份 1（自动重启服务器进行彻底恢复）'),
        ('confirm', '确认待执行的回档或删除操作'),
        ('abort', '取消待确认或正在倒计时的回档操作'),
    ]
    parts = [RText('=== Machine State 使用帮助 ===\n', RColor.gold, RStyle.bold)]
    admin = source is None or has_admin_access(source)
    cfg = _perm_config
    for command, desc in examples:
        if admin or can_use_command(source, command.split()[0]):
            parts.append(cmd_line('!!ms ' + command, desc))
    if cfg is None:
        hint = '权限配置错误，仅允许控制台操作。'
    else:
        basic = MCDR_LEVEL_LABELS[cfg['basic_mcdr_level']]
        manager = MCDR_LEVEL_LABELS[cfg['admin_mcdr_level']]
        op = f' 或 OP≥{cfg["mc_op_level"]}' if cfg['allow_mc_op'] else ''
        hint = f'基础命令需 MCDR {basic} 及以上，管理命令需 MCDR {manager} 及以上{op}。'
    parts.append(RText(hint, RColor.yellow))
    return RTextList(*parts)


def _check_name(name):
    if not NAME_RE.fullmatch(name):
        raise ValueError('名称只允许 1 到 48 位字母、数字、下划线和连字符')
    return name


def _check_player(player):
    if not player or not PLAYER_RE.fullmatch(player):
        raise ValueError('无效的玩家名')
    return player


def _check_coord(val):
    try:
        num = int(val)
    except (TypeError, ValueError) as exc:
        raise ValueError('坐标必须是整数') from exc
    if num < COORD_MIN or num > COORD_MAX:
        raise ValueError('坐标超出世界边界')
    return num


def _resolve_dim(raw_dim):
    dim = DIM_MAP.get(str(raw_dim))
    if dim is None:
        raise ValueError('无效维度，请使用 0(主世界)、-1(下界) 或 1(末地)')
    return dim


def _prefix(player):
    if player is None:
        return 'mslive'
    return f'mslive @{_check_player(player)}'


def build_pmake_cmd(x1, z1, x2, z2, dim, name, player=None):
    cx1, cz1, cx2, cz2 = (_check_coord(v) for v in (x1, z1, x2, z2))
    dim_id = _resolve_dim(dim)
    _check_name(name)
    return f'execute in minecraft:{dim_id} run {_prefix(player)} pmake {name} {cx1} {cz1} {cx2} {cz2}'


def build_make_cmd(name, player=None):
    _check_name(name)
    return f'{_prefix(player)} make {name}'


def build_jmake_cmd(name, player):
    _check_name(name)
    p = _check_player(player)
    return f'{_prefix(p)} jmake {p} {name}'


def build_wand_cmd(action, player):
    if action not in WAND_ACTIONS:
        raise ValueError(f'无效 wand 操作，可选: {", ".join(WAND_ACTIONS)}')
    p = _check_player(player)
    return f'{_prefix(p)} wand {p} {action}'


def build_list_cmd(player=None):
    return f'{_prefix(player)} list'


def build_back_cmd(kind, name, player=None):
    _check_name(name)
    sub = {'global': 'gback', 'region': 'rback', 'undo': 'uback',
           'auto/global': 'auto gback', 'auto/region': 'auto rback'}[kind]
    return f'{_prefix(player)} {sub} {name}'


def build_del_cmd(kind, name, player=None):
    _check_name(name)
    sub = {'global': 'gdel', 'region': 'rdel', 'undo': 'udel',
           'auto/global': 'auto gdel', 'auto/region': 'auto rdel'}[kind]
    return f'{_prefix(player)} {sub} {name}'


def build_inspect_cmd(dim, name, player=None):
    dim_id = _resolve_dim(dim)
    _check_name(name)
    return f'execute in minecraft:{dim_id} run {_prefix(player)} inspect {name}'


def build_restore_cmd(dim, name, player=None):
    dim_id = _resolve_dim(dim)
    _check_name(name)
    return f'execute in minecraft:{dim_id} run {_prefix(player)} restore {name} CONFIRM'


def translate(raw, player=None):
    if '\n' in raw or '\r' in raw:
        raise ValueError('命令不能包含换行符')
    words = raw.split()
    if not words:
        raise ValueError(HELP)
    head = words[0]
    if head == 'list' and len(words) == 1:
        return build_list_cmd(player)
    if head == 'pmake' and len(words) == 8 and words[5] == 'in':
        return build_pmake_cmd(words[1], words[2], words[3], words[4], words[6], words[7], player)
    if head == 'make' and len(words) == 2:
        return build_make_cmd(words[1], player)
    if head == 'jmake' and len(words) == 2:
        if not player:
            raise ValueError('!!ms jmake 只能由游戏内玩家执行')
        return build_jmake_cmd(words[1], player)
    if head == 'wand' and len(words) in (1, 2):
        if not player:
            raise ValueError('!!ms wand 只能由游戏内玩家执行')
        return build_wand_cmd(words[1] if len(words) == 2 else 'toggle', player)
    if head == 'listu' and len(words) == 1:
        return f'{_prefix(player)} listu'
    if head == 'backu' and len(words) == 2:
        return build_back_cmd('undo', words[1], player)
    if head == 'delu' and len(words) == 2:
        return build_del_cmd('undo', words[1], player)
    if head == 'backg' and len(words) == 2:
        return build_back_cmd('global', words[1], player)
    if head == 'backj' and len(words) == 2:
        return build_back_cmd('region', words[1], player)
    if head == 'delg' and len(words) == 2:
        return build_del_cmd('global', words[1], player)
    if head == 'delj' and len(words) == 2:
        return build_del_cmd('region', words[1], player)
    if len(words) >= 3 and head in ('overworld', 'the_nether', 'the_end'):
        dim, action, name, *rest = words
        if action == 'inspect' and not rest:
            return build_inspect_cmd(dim, name, player)
        if action == 'restore' and rest == ['CONFIRM']:
            return build_restore_cmd(dim, name, player)
    raise ValueError(HELP)


def load_catalog(kind):
    if kind == 'undo':
        items = [
            dict(item, scope=scope)
            for scope in ('region', 'global')
            for item in load_catalog(f'undo/{scope}')
        ]
        return sorted(items, key=lambda item: item.get('created_at', 0), reverse=True)
    path = _catalog_root / kind / 'catalog.json'
    if not path.is_file():
        return []
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
        items = data.get('items', [])
        return items if isinstance(items, list) else []
    except Exception:
        return []


def find_item(kind, name):
    for item in load_catalog(kind):
        if item.get('name') == name:
            return item
    return None


def _suggest_global_names():
    return [item['name'] for item in load_catalog('global') if 'name' in item]


def _suggest_region_names():
    return [item['name'] for item in load_catalog('region') if 'name' in item]


def _suggest_undo_names():
    return [item['name'] for item in load_catalog('undo') if 'name' in item]


def _suggest_full_names():
    return [item['name'] for item in load_catalog('all') if 'name' in item]


def _suggest_all_names():
    seen = []
    for name in _suggest_global_names() + _suggest_region_names() + _suggest_full_names():
        if name not in seen:
            seen.append(name)
    return seen


def _all_root(kind='all'):
    if kind not in ('all', 'auto/all'):
        raise ValueError('无效完全备份目录')
    return _catalog_root / kind


def _all_blobs_dir(kind='all'):
    return _all_root(kind) / 'blobs'


def _all_manifests_dir(kind='all'):
    return _all_root(kind) / 'manifests'


def _all_blob_path(sha256_hex, kind='all'):
    return _all_blobs_dir(kind) / sha256_hex[:2] / f'{sha256_hex}.zlib'


def _read_level_name(working_dir):
    props = Path(working_dir) / 'server.properties'
    if not props.is_file():
        return 'world'
    try:
        for raw_line in props.read_text(encoding='utf-8', errors='replace').splitlines():
            line = raw_line.strip()
            if not line or line.startswith('#') or line.startswith('!'):
                continue
            if '=' in line:
                k, v = line.split('=', 1)
            elif ':' in line:
                k, v = line.split(':', 1)
            else:
                continue
            if k.strip() == 'level-name':
                val = v.strip().replace('\\:', ':').replace('\\\\', '\\')
                if val:
                    return val
    except Exception:
        pass
    return 'world'


def resolve_world_dir(working_dir=None, hint_world_dir=None, fallback_world_name=None):
    if hint_world_dir:
        candidate = Path(hint_world_dir)
        if candidate.is_dir():
            return candidate.resolve()
    base = Path(working_dir) if working_dir is not None else _server_working_dir
    props = base / 'server.properties'
    if props.is_file():
        level_name = _read_level_name(base)
    elif fallback_world_name:
        level_name = fallback_world_name
    else:
        level_name = 'world'
    p = Path(level_name)
    return p.resolve() if p.is_absolute() else (base / p).resolve()


def _validate_rel_path(rel):
    if not isinstance(rel, str) or not rel:
        raise ValueError(f'无效的相对路径: {rel!r}')
    if '\\' in rel or rel.startswith('/') or rel.endswith('/'):
        raise ValueError(f'非法路径格式: {rel!r}')
    parts = rel.split('/')
    if not parts or ':' in parts[0]:
        raise ValueError(f'非法路径格式: {rel!r}')
    for part in parts:
        if part in ('', '.', '..'):
            raise ValueError(f'路径包含越界段: {rel!r}')
    if parts[-1] == 'session.lock':
        raise ValueError('备份清单不应包含 session.lock')
    return rel


def _sha256_file(path):
    hasher = hashlib.sha256()
    with open(path, 'rb') as f:
        while True:
            chunk = f.read(BLOB_IO_CHUNK_SIZE)
            if not chunk:
                break
            hasher.update(chunk)
    return hasher.hexdigest()


def _store_file_blob(src_path, blobs_dir):
    tmp_dir = blobs_dir / '_tmp'
    tmp_dir.mkdir(parents=True, exist_ok=True)
    last_err = None
    for _ in range(3):
        st1 = src_path.stat()
        tmp_path = tmp_dir / f'blob-{uuid.uuid4().hex}.tmp'
        hasher = hashlib.sha256()
        comp = zlib.compressobj(level=BLOB_COMPRESS_LEVEL)
        actual_size = 0
        try:
            with open(src_path, 'rb') as fin, open(tmp_path, 'wb') as fout:
                while True:
                    chunk = fin.read(BLOB_IO_CHUNK_SIZE)
                    if not chunk:
                        break
                    actual_size += len(chunk)
                    hasher.update(chunk)
                    compressed = comp.compress(chunk)
                    if compressed:
                        fout.write(compressed)
                tail = comp.flush()
                if tail:
                    fout.write(tail)
            st2 = src_path.stat()
            if st1.st_size != st2.st_size or st1.st_mtime_ns != st2.st_mtime_ns or actual_size != st2.st_size:
                last_err = IOError(f'文件在备份期间发生变化: {src_path}')
                tmp_path.unlink(missing_ok=True)
                time.sleep(0.05)
                continue
            digest = hasher.hexdigest()
            final_path = blobs_dir / digest[:2] / f'{digest}.zlib'
            if final_path.is_file():
                tmp_path.unlink(missing_ok=True)
                return digest, actual_size, st2.st_mtime_ns, False, 0
            final_path.parent.mkdir(parents=True, exist_ok=True)
            written_size = tmp_path.stat().st_size
            os.replace(tmp_path, final_path)
            return digest, actual_size, st2.st_mtime_ns, True, written_size
        except FileNotFoundError:
            tmp_path.unlink(missing_ok=True)
            raise
        except Exception as exc:
            tmp_path.unlink(missing_ok=True)
            last_err = exc
            time.sleep(0.05)
    raise IOError(f'读取文件失败: {src_path} ({last_err})')


def _read_all_manifest_file(path):
    with gzip.open(path, 'rt', encoding='utf-8') as f:
        data = json.load(f)
    if not isinstance(data, dict) or data.get('type') != 'all_incremental':
        raise ValueError(f'无效的完全备份清单: {path.name}')
    return data


def _write_json_atomic(path, obj, compressed=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.parent / f'.{path.name}.{uuid.uuid4().hex}.tmp'
    try:
        if compressed:
            with gzip.open(tmp, 'wt', encoding='utf-8', compresslevel=3) as f:
                json.dump(obj, f, ensure_ascii=False, separators=(',', ':'))
        else:
            tmp.write_text(json.dumps(obj, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
        size = tmp.stat().st_size
        os.replace(tmp, path)
        return size
    finally:
        tmp.unlink(missing_ok=True)


def _rebuild_all_catalog(kind='all'):
    manifests_dir = _all_manifests_dir(kind)
    items = []
    if manifests_dir.is_dir():
        for p in manifests_dir.iterdir():
            if not p.is_file() or not p.name.endswith('.json.gz'):
                continue
            try:
                m = _read_all_manifest_file(p)
                name = str(m.get('name') or p.name[:-len('.json.gz')])
                items.append({
                    'name': name,
                    'world_name': str(m.get('world_name', 'world')),
                    'created_at': int(m.get('created_at', 0)),
                    'size_bytes': int(m.get('written_bytes', 0)),
                    'logical_size_bytes': int(m.get('total_size_bytes', 0)),
                    'tick': int(m.get('tick', 0)),
                    'total_files': int(m.get('total_files', len(m.get('files', [])))),
                    'changed_files': int(m.get('changed_files', 0)),
                    'new_blobs': int(m.get('new_blobs', 0)),
                    'reused_blobs': int(m.get('reused_blobs', 0)),
                })
            except Exception:
                continue
    items.sort(key=lambda x: (x['created_at'], x['name']), reverse=True)
    _write_json_atomic(_all_root(kind) / 'catalog.json', {'type': 'all', 'items': items}, compressed=False)
    return items


def _load_latest_all_manifest(kind='all'):
    manifests_dir = _all_manifests_dir(kind)
    if not manifests_dir.is_dir():
        return '', {}
    latest = None
    latest_ts = -1
    for p in manifests_dir.iterdir():
        if not p.is_file() or not p.name.endswith('.json.gz'):
            continue
        try:
            m = _read_all_manifest_file(p)
            ts = int(m.get('created_at', 0))
            if ts >= latest_ts:
                latest_ts = ts
                latest = m
        except Exception:
            continue
    if latest is None:
        return '', {}
    index = {}
    for entry in latest.get('files', []):
        rel = entry.get('path')
        if rel:
            index[rel] = entry
    return str(latest.get('name', '')), index


def create_all_backup(name, world_dir, tick=0, kind='all'):
    _check_name(name)
    world_path = Path(world_dir).resolve()
    if not world_path.is_dir():
        raise FileNotFoundError(f'世界目录不存在: {world_path}')
    manifests_dir = _all_manifests_dir(kind)
    manifest_file = manifests_dir / f'{name}.json.gz'
    if manifest_file.exists() or find_item(kind, name) is not None:
        raise ValueError(f'完全备份名已存在: {name}')

    start = time.monotonic()
    blobs_dir = _all_blobs_dir(kind)
    blobs_dir.mkdir(parents=True, exist_ok=True)
    manifests_dir.mkdir(parents=True, exist_ok=True)

    parent_name, prev_index = _load_latest_all_manifest(kind)

    files_list = []
    empty_dirs = []
    total_size_bytes = 0
    written_bytes = 0
    changed_files = 0
    new_blobs = 0
    reused_blobs = 0

    for cur_root, dirnames, filenames in os.walk(world_path, followlinks=False):
        cur_path = Path(cur_root)
        # Skip symlinked directories to avoid cycles or escaping the world directory
        dirnames[:] = sorted(d for d in dirnames if not (cur_path / d).is_symlink())
        filenames.sort()

        rel_dir = cur_path.relative_to(world_path)
        valid_files = []
        for fn in filenames:
            if fn == 'session.lock':
                continue
            full = cur_path / fn
            if full.is_symlink():
                continue
            valid_files.append((fn, full))

        if not dirnames and not valid_files and rel_dir != Path('.'):
            empty_dirs.append(_validate_rel_path(rel_dir.as_posix()))

        for fn, full in valid_files:
            rel_posix = _validate_rel_path((rel_dir / fn).as_posix() if rel_dir != Path('.') else fn)
            try:
                st = full.stat()
            except FileNotFoundError:
                continue

            prev = prev_index.get(rel_posix)
            if (
                prev is not None
                and int(prev.get('size', -1)) == st.st_size
                and int(prev.get('mtime_ns', -1)) == st.st_mtime_ns
                and isinstance(prev.get('sha256'), str)
                and SHA256_RE.fullmatch(prev['sha256'])
                and _all_blob_path(prev['sha256'], kind).is_file()
            ):
                files_list.append({
                    'path': rel_posix,
                    'size': st.st_size,
                    'mtime_ns': st.st_mtime_ns,
                    'sha256': prev['sha256'],
                })
                total_size_bytes += st.st_size
                reused_blobs += 1
                continue

            try:
                digest, actual_size, mtime_ns, is_new, blob_written = _store_file_blob(full, blobs_dir)
            except FileNotFoundError:
                continue
            files_list.append({
                'path': rel_posix,
                'size': actual_size,
                'mtime_ns': mtime_ns,
                'sha256': digest,
            })
            total_size_bytes += actual_size
            changed_files += 1
            if is_new:
                new_blobs += 1
                written_bytes += blob_written
            else:
                reused_blobs += 1

    now_ms = int(time.time() * 1000)
    manifest = {
        'schema': 1,
        'type': 'all_incremental',
        'name': name,
        'world_name': world_path.name,
        'created_at': now_ms,
        'tick': int(tick or 0),
        'parent': parent_name,
        'total_files': len(files_list),
        'total_size_bytes': total_size_bytes,
        'written_bytes': written_bytes,
        'changed_files': changed_files,
        'new_blobs': new_blobs,
        'reused_blobs': reused_blobs,
        'empty_dirs': empty_dirs,
        'files': files_list,
    }
    manifest_size = _write_json_atomic(manifest_file, manifest, compressed=True)
    if manifest_size > 0:
        manifest['written_bytes'] = written_bytes + manifest_size
        _write_json_atomic(manifest_file, manifest, compressed=True)
    _rebuild_all_catalog(kind)
    elapsed_s = time.monotonic() - start
    return {
        'name': name,
        'world_name': world_path.name,
        'total_files': len(files_list),
        'changed_files': changed_files,
        'new_blobs': new_blobs,
        'reused_blobs': reused_blobs,
        'total_size_bytes': total_size_bytes,
        'written_bytes': manifest['written_bytes'],
        'elapsed_s': elapsed_s,
    }


def validate_all_backup(name, kind='all'):
    _check_name(name)
    manifest_file = _all_manifests_dir(kind) / f'{name}.json.gz'
    if not manifest_file.is_file():
        raise FileNotFoundError(f'完全备份不存在: {name}')
    manifest = _read_all_manifest_file(manifest_file)
    files = manifest.get('files')
    if not isinstance(files, list):
        raise ValueError(f'完全备份清单格式损坏: {name}')
    for d in manifest.get('empty_dirs', []):
        _validate_rel_path(d)
    seen = set()
    for entry in files:
        if not isinstance(entry, dict):
            raise ValueError(f'完全备份清单文件项损坏: {name}')
        rel = _validate_rel_path(entry.get('path'))
        if rel in seen:
            raise ValueError(f'完全备份清单存在重复路径: {rel}')
        seen.add(rel)
        digest = entry.get('sha256', '')
        if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
            raise ValueError(f'完全备份文件校验和无效: {rel}')
        if not _all_blob_path(digest, kind).is_file():
            raise FileNotFoundError(f'缺少完全备份数据块: {digest} ({rel})')
    return manifest


def restore_all_backup(name, world_dir, kind='all'):
    start = time.monotonic()
    manifest = validate_all_backup(name, kind)
    world_path = Path(world_dir).resolve()
    world_path.parent.mkdir(parents=True, exist_ok=True)

    token = uuid.uuid4().hex[:10]
    stage_dir = world_path.parent / f'{world_path.name}.ms_restore_tmp_{token}'
    backup_old = world_path.parent / f'{world_path.name}.ms_pre_restore_{token}'
    hardlinked = 0
    extracted = 0

    try:
        stage_dir.mkdir(parents=True, exist_ok=False)
        for rel_dir in manifest.get('empty_dirs', []):
            (stage_dir / Path(*rel_dir.split('/'))).mkdir(parents=True, exist_ok=True)

        world_exists = world_path.is_dir()
        for entry in manifest['files']:
            rel = entry['path']
            expected_sha = entry['sha256']
            expected_size = int(entry['size'])
            mtime_ns = int(entry.get('mtime_ns', 0))
            parts = rel.split('/')
            dst = stage_dir / Path(*parts)
            dst.parent.mkdir(parents=True, exist_ok=True)

            linked = False
            if world_exists:
                existing = world_path / Path(*parts)
                try:
                    if (
                        existing.is_file()
                        and not existing.is_symlink()
                        and existing.stat().st_size == expected_size
                        and _sha256_file(existing) == expected_sha
                    ):
                        os.link(existing, dst)
                        hardlinked += 1
                        linked = True
                except OSError:
                    dst.unlink(missing_ok=True)
                    linked = False
            if linked:
                continue

            blob_path = _all_blob_path(expected_sha, kind)
            hasher = hashlib.sha256()
            decomp = zlib.decompressobj()
            written = 0
            with open(blob_path, 'rb') as fin, open(dst, 'wb') as fout:
                while True:
                    compressed = fin.read(BLOB_IO_CHUNK_SIZE)
                    if not compressed:
                        break
                    plain = decomp.decompress(compressed)
                    if plain:
                        written += len(plain)
                        hasher.update(plain)
                        fout.write(plain)
                tail = decomp.flush()
                if tail:
                    written += len(tail)
                    hasher.update(tail)
                    fout.write(tail)
            if not decomp.eof or decomp.unused_data:
                raise IOError(f'数据块解压不完整: {rel}')
            actual_sha = hasher.hexdigest()
            if actual_sha != expected_sha or written != expected_size:
                raise IOError(f'数据块校验失败: {rel} (expected {expected_sha}, got {actual_sha})')
            if mtime_ns > 0:
                try:
                    os.utime(dst, ns=(mtime_ns, mtime_ns))
                except OSError:
                    pass
            extracted += 1

        had_old = world_path.exists()
        if had_old:
            world_path.rename(backup_old)
        try:
            stage_dir.rename(world_path)
        except Exception:
            if had_old and backup_old.exists() and not world_path.exists():
                backup_old.rename(world_path)
            raise
        if had_old and backup_old.exists():
            shutil.rmtree(backup_old, ignore_errors=True)
    finally:
        if stage_dir.exists():
            shutil.rmtree(stage_dir, ignore_errors=True)

    return {
        'name': name,
        'world_dir': str(world_path),
        'total_files': len(manifest['files']),
        'hardlinked': hardlinked,
        'extracted': extracted,
        'elapsed_s': time.monotonic() - start,
    }


def delete_all_backup(name, kind='all'):
    return _delete_full_batch(kind, {_check_name(name): None})


def _delete_full_batch(kind, selected):
    manifests_dir = _all_manifests_dir(kind)
    files = []
    for name, expected in selected.items():
        path = manifests_dir / f'{_check_name(name)}.json.gz'
        manifest = _read_all_manifest_file(path)
        if expected is not None and manifest.get('created_at') != expected:
            raise ValueError(f'完全备份已变化: {name}')
        files.append(path)
    # Check every surviving manifest before unlinking or collecting shared data.
    referenced = set()
    removed = set(files)
    for path in manifests_dir.glob('*.json.gz'):
        if path in removed:
            continue
        manifest = _read_all_manifest_file(path)
        for entry in manifest['files']:
            digest = entry['sha256']
            if not SHA256_RE.fullmatch(digest):
                raise ValueError(f'清单损坏，已取消删除: {path.name}')
            referenced.add(digest)
    try:
        for path in files:
            path.unlink()
    finally:
        _rebuild_all_catalog(kind)

    gc_count = 0
    gc_bytes = 0
    blobs_dir = _all_blobs_dir(kind)
    if blobs_dir.is_dir():
        for shard in list(blobs_dir.iterdir()):
            if not shard.is_dir() or shard.name == '_tmp':
                continue
            for blob in list(shard.iterdir()):
                if not blob.is_file() or not blob.name.endswith('.zlib'):
                    continue
                digest = blob.name[:-len('.zlib')]
                if digest not in referenced:
                    try:
                        gc_bytes += blob.stat().st_size
                        blob.unlink(missing_ok=True)
                        gc_count += 1
                    except OSError:
                        pass
            try:
                if not any(shard.iterdir()):
                    shard.rmdir()
            except OSError:
                pass
    return gc_count, gc_bytes


def format_size(size_bytes):
    n = max(0, int(size_bytes or 0))
    if n < 1024:
        return f'{n:.2f}B'
    for unit in ('KB', 'MB', 'GB', 'TB'):
        n /= 1024.0
        if n < 1024.0 or unit == 'TB':
            return f'{n:.2f}{unit}'
    return f'{n:.2f}TB'


def format_time(epoch_ms):
    if not epoch_ms:
        return '未知时间'
    return time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(float(epoch_ms) / 1000.0))


def _kind_label(kind):
    if kind.startswith('auto/'):
        return '自动' + _kind_label(kind[5:])
    if kind == 'batch':
        return '批量操作'
    if kind == 'undo':
        return '自动 Undo'
    if kind == 'global':
        return '全局备份'
    if kind == 'all':
        return '完全备份'
    return '区域备份'


def _dim_cn(dim):
    return DIM_LABELS.get(dim, str(dim))


def _format_list_message(kind, page=1):
    items = load_catalog(kind)
    automatic = kind.startswith('auto/')
    kind = kind.removeprefix('auto/')
    total = len(items)
    if kind == 'undo':
        title, title_color = '【自动 Undo】', RColor.yellow
        if not items:
            return RText(title + '\n暂无 Undo。区域或全局回档前会自动保存。', title_color)
        list_cmd, back_cmd, del_cmd, show_cmd = '!!ms listu', '!!ms backu', '!!ms delu', '!!ms showu'
    elif kind == 'global':
        title, title_color = '【全局备份】', RColor.light_purple
        list_cmd, back_cmd, del_cmd, show_cmd, hint = '!!ms list', '!!ms backg', '!!ms delg', '!!ms showg', '!!ms make 1'
    elif kind == 'all':
        title, title_color = '【完全备份】', RColor.gold
        list_cmd, back_cmd, del_cmd, show_cmd, hint = '!!ms lista', '!!ms backa', '!!ms dela', '!!ms showa', '!!ms amake 1'
    else:
        title, title_color = '【区域备份】', RColor.aqua
        list_cmd, back_cmd, del_cmd, show_cmd, hint = '!!ms listj', '!!ms backj', '!!ms delj', '!!ms showj', '!!ms jmake 1'

    if automatic:
        title = f'【自动{_kind_label(kind)}】'
        list_cmd, back_cmd, show_cmd = [cmd.replace('!!ms ', '!!ms auto ') for cmd in (list_cmd, back_cmd, show_cmd)]
        del_cmd = del_cmd.replace('!!ms del', '!!ms auto remove')
        if not items:
            return RText(title + '\n暂无自动备份。输入 !!ms auto help 查看设置方法。', title_color)
    lines = [RText(title + '\n', title_color, RStyle.bold)]
    if total == 0:
        lines.append(RText(f'暂无{_kind_label(kind)}，可使用 ', RColor.gray))
        lines.append(RText(hint, RColor.aqua).h('点击填充命令').c(RAction.suggest_command, hint))
        lines.append(RText(' 创建。\n', RColor.gray))
        return RTextList(*lines)

    total_pages = max(1, math.ceil(total / PAGE_SIZE))
    page = max(1, min(int(page), total_pages))
    start = (page - 1) * PAGE_SIZE
    end = min(total, start + PAGE_SIZE)

    for idx in range(start, end):
        slot = idx + 1
        item = items[idx]
        name = str(item.get('name', ''))
        size_str = format_size(item.get('size_bytes', 0))
        date_str = format_time(item.get('created_at', 0))
        tick = item.get('tick', 0)

        scope = item['scope'] if kind == 'undo' else kind
        if scope == 'global':
            dims = ', '.join(_dim_cn(d) for d in item.get('dimensions', [])) or '未知'
            hover_slot = (
                f'类型: §d全局增量备份\n'
                f'§f注释: §e{name}\n'
                f'§f维度: §a{dims}\n'
                f'§f本次采集/总区块: §b{item.get("active_chunks", 0)}/{item.get("total_chunks", 0)}\n'
                f'§f新增/复用Blob: §a{item.get("new_blobs", 0)}§f/§7{item.get("reused_blobs", 0)}\n'
                f'§f游戏刻: §7{tick}'
            )
        elif kind == 'all':
            logical_str = format_size(item.get('logical_size_bytes', 0))
            hover_slot = (
                f'类型: §6完全增量备份（含玩家数据）\n'
                f'§f注释: §e{name}\n'
                f'§f世界: §a{item.get("world_name", "world")}\n'
                f'§f逻辑总大小: §b{logical_str} §7(增量 {size_str})\n'
                f'§f变更/总文件数: §b{item.get("changed_files", 0)}/{item.get("total_files", 0)}\n'
                f'§f新增/复用Blob: §a{item.get("new_blobs", 0)}§f/§7{item.get("reused_blobs", 0)}\n'
                f'§f游戏刻: §7{tick}\n'
                f'§e提示: 回档将自动重启服务器以彻底恢复'
            )
        else:
            dim = _dim_cn(item.get('dimension', 'minecraft:overworld'))
            lo = item.get('lo', [0, 0, 0])
            hi = item.get('hi', [0, 0, 0])
            hover_slot = (
                f'类型: §b区域运行态备份\n'
                f'§f注释: §e{name}\n'
                f'§f维度: §a{dim}\n'
                f'§f范围: §b({lo[0]},{lo[2]})→({hi[0]},{hi[2]})\n'
                f'§f游戏刻: §7{tick}'
            )

        scope_text = ('[全局] ' if scope == 'global' else '[区域] ') if kind == 'undo' else ''
        row = RTextList(
            RText(scope_text + '[槽位', RColor.white).h(hover_slot),
            RText(str(slot), RColor.gold).h(hover_slot),
            RText('] ', RColor.white).h(hover_slot),
            RText('[C]', RColor.gold)
            .h(f'查看槽位§6{slot}§f (注释: §e{name}§f) 详细信息')
            .c(RAction.suggest_command, f'{show_cmd} {name}'),
            RText(' '),
            RText('[▷]', RColor.green)
            .h(f'回档至槽位§6{slot}§f (注释: §e{name}§f)')
            .c(RAction.suggest_command, f'{back_cmd} {name}'),
            RText(' '),
            RText('[x]', RColor.red)
            .h(f'删除槽位§6{slot}§f (注释: §e{name}§f)')
            .c(RAction.suggest_command, f'{del_cmd} {name}'),
            RText(' '),
            RText(size_str, RColor.green),
            RText(f' {date_str} 注释: ', RColor.white),
            RText(name + '\n', RColor.white),
        )
        lines.append(row)

    footer = []
    if page > 1:
        footer.append(
            RText('[◀] ', RColor.aqua)
            .h(f'上一页 (第{page - 1}页)')
            .c(RAction.suggest_command, f'{list_cmd} {page - 1}')
        )
    footer.extend([
        RText('[第', RColor.white),
        RText(str(page), RColor.green),
        RText('页/共', RColor.white),
        RText(str(total_pages), RColor.yellow),
        RText('页] ', RColor.white),
    ])
    if page < total_pages:
        footer.append(
            RText('[▶] ', RColor.aqua)
            .h(f'下一页 (第{page + 1}页)')
            .c(RAction.suggest_command, f'{list_cmd} {page + 1}')
        )
    footer.extend([
        RText('[共有', RColor.white),
        RText(str(total), RColor.yellow),
        RText('个备份]', RColor.white),
    ])
    lines.append(RTextList(*footer))
    return RTextList(*lines)


def _format_show_message(kind, name):
    item = find_item(kind, name)
    if item is None:
        return RText(f'[MachineState] 未找到{_kind_label(kind)}: {name}', RColor.red)
    date_str = format_time(item.get('created_at', 0))
    size_str = format_size(item.get('size_bytes', 0))
    tick = item.get('tick', 0)
    label = _kind_label(kind)
    automatic = kind.startswith('auto/')
    prefix = '!!ms auto' if automatic else '!!ms'
    kind = kind.removeprefix('auto/')
    suffix = {'global': 'g', 'region': 'j', 'all': 'a', 'undo': 'u'}[kind]
    scope = item['scope'] if kind == 'undo' else kind
    back_cmd = f'{prefix} back{suffix} {name}'
    del_cmd = f'{prefix} remove{suffix} {name}' if automatic else f'{prefix} del{suffix} {name}'
    parts = [
        RText(f'=== {label}详情: {name} ===\n', RColor.gold, RStyle.bold),
        RText(f'创建时间: {date_str} | 大小: {size_str} | 游戏刻: {tick}\n', RColor.white),
    ]
    if kind == 'undo':
        parts.append(RText(f'来源: {_kind_label(scope)}回档前的自动快照\n', RColor.yellow))
    if scope == 'global':
        dims = ', '.join(_dim_cn(d) for d in item.get('dimensions', [])) or '未知'
        parts.append(
            RText(
                f'维度: {dims} | 本次采集/总区块: {item.get("active_chunks", 0)}/{item.get("total_chunks", 0)} '
                f'| 新增/复用Blob: {item.get("new_blobs", 0)}/{item.get("reused_blobs", 0)}\n',
                RColor.gray,
            )
        )
    elif kind == 'all':
        logical_str = format_size(item.get('logical_size_bytes', 0))
        parts.append(
            RText(
                f'世界: {item.get("world_name", "world")} | 逻辑总大小: {logical_str} '
                f'| 变更/总文件: {item.get("changed_files", 0)}/{item.get("total_files", 0)} '
                f'| 新增/复用Blob: {item.get("new_blobs", 0)}/{item.get("reused_blobs", 0)}\n',
                RColor.gray,
            )
        )
    else:
        dim = _dim_cn(item.get('dimension', 'minecraft:overworld'))
        lo = item.get('lo', [0, 0, 0])
        hi = item.get('hi', [0, 0, 0])
        parts.append(
            RText(
                f'维度: {dim} | 选区: ({lo[0]},{lo[1]},{lo[2]})→({hi[0]},{hi[1]},{hi[2]})\n',
                RColor.gray,
            )
        )
    parts.extend([
        RText('[▷ 回档]', RColor.green).h('点击准备回档').c(RAction.suggest_command, back_cmd),
        RText('  '),
        RText('[x 删除]', RColor.red).h('点击准备删除').c(RAction.suggest_command, del_cmd),
    ])
    return RTextList(*parts)


def _format_confirm_prompt(action, kind, name, created_at):
    act_cn = '回档' if action == 'restore' else '删除'
    act_color = RColor.gold if action == 'restore' else RColor.red
    date_str = format_time(created_at)
    if action == 'restore' and kind in ('all', 'auto/all'):
        extra = '（确认后将进入 10 秒倒计时，并重启服务器以彻底恢复所有世界与玩家数据）'
    elif action == 'restore':
        extra = '（确认后将进入 10 秒倒计时）'
    else:
        extra = ''
    return RTextList(
        RText(f'[MachineState] 即将{act_cn}{_kind_label(kind)} ', RColor.yellow),
        RText(f'注释: {name}', act_color, RStyle.bold),
        RText(f' (创建于 {date_str}){extra}\n', RColor.gray),
        RText('请使用 ', RColor.white),
        RText('!!ms confirm', RColor.green, RStyle.bold)
        .h('点击填充确认命令')
        .c(RAction.suggest_command, '!!ms confirm'),
        RText(f' 确认{act_cn}，或 ', RColor.white),
        RText('!!ms abort', RColor.red, RStyle.bold)
        .h('点击填充取消命令')
        .c(RAction.suggest_command, '!!ms abort'),
        RText(f' 取消（{int(CONFIRM_TIMEOUT_SECONDS)}秒内有效）', RColor.white),
    )


def _broadcast(server, message):
    if hasattr(server, 'broadcast'):
        server.broadcast(message)
    elif hasattr(server, 'say'):
        server.say(message)


def _log_info(server, msg):
    logger = getattr(server, 'logger', None)
    if logger is not None and hasattr(logger, 'info'):
        logger.info(msg)


def _log_error(server, msg):
    logger = getattr(server, 'logger', None)
    if logger is not None and hasattr(logger, 'error'):
        logger.error(msg)


def _is_server_running(server):
    fn = getattr(server, 'is_server_running', None)
    if callable(fn):
        res = fn()
        return res is True
    return False


def _begin_all_op(label, allow_during_countdown=False):
    global _active_all_op
    with _state_lock:
        if _active_all_op is not None:
            return False, f'当前正在执行完全备份操作 ({_active_all_op})，请稍后再试'
        if not allow_during_countdown and _countdown_abort is not None:
            return False, '当前有回档倒计时正在进行，请稍后再试'
        _active_all_op = label
        return True, ''


def _end_all_op(label):
    global _active_all_op
    with _state_lock:
        if _active_all_op == label:
            _active_all_op = None


def _flush_server_for_all_backup(server):
    global _flush_state
    if not _is_server_running(server):
        return {'used_flush': False, 'mode': 'offline', 'token': '', 'tick': 0, 'world': None}

    token = uuid.uuid4().hex[:12]
    state = {
        'token': token,
        'mode': 'mod',
        'event': threading.Event(),
        'vanilla_saved': threading.Event(),
        'ok': False,
        'tick': 0,
        'world': None,
        'error': None,
        'fallback': False,
    }
    with _state_lock:
        _flush_state = state

    try:
        server.execute(f'mslive aflush {token}')
        if not state['event'].wait(FLUSH_TIMEOUT_SECONDS):
            server.execute(f'mslive aresume {token}')
            raise TimeoutError('等待服务端落盘刷新 (mslive aflush) 超时')
        if state['fallback']:
            state['mode'] = 'vanilla'
            server.execute('save-off')
            server.execute('save-all flush')
            if not state['vanilla_saved'].wait(FLUSH_TIMEOUT_SECONDS):
                server.execute('save-on')
                raise TimeoutError('等待服务端 save-all flush 超时')
            return {'used_flush': True, 'mode': 'vanilla', 'token': token, 'tick': 0, 'world': None}
        if state['error']:
            raise RuntimeError(state['error'])
        if not state['ok']:
            raise RuntimeError('服务端落盘刷新未返回成功状态')
        return {
            'used_flush': True,
            'mode': 'mod',
            'token': token,
            'tick': state['tick'],
            'world': state['world'],
        }
    finally:
        with _state_lock:
            if _flush_state is state:
                _flush_state = None


def _resume_server_after_all_backup(server, flush_info):
    if not flush_info or not flush_info.get('used_flush'):
        return
    if not _is_server_running(server):
        return
    if flush_info.get('mode') == 'mod':
        server.execute(f'mslive aresume {flush_info["token"]}')
    else:
        server.execute('save-on')


def _run_amake_worker(server, source, name, op_label):
    flush_info = None
    try:
        flush_info = _flush_server_for_all_backup(server)
        world_dir = resolve_world_dir(hint_world_dir=flush_info.get('world'))
        stats = create_all_backup(name, world_dir, tick=flush_info.get('tick', 0))
        msg = RText(
            f'[MachineState] 完全增量备份 "{name}" 完成！'
            f'文件: {stats["total_files"]} (变更 {stats["changed_files"]}, '
            f'新增Blob {stats["new_blobs"]}, 复用 {stats["reused_blobs"]}), '
            f'总大小: {format_size(stats["total_size_bytes"])}, '
            f'增量写入: +{format_size(stats["written_bytes"])}, '
            f'耗时: {stats["elapsed_s"]:.2f}s',
            RColor.green,
        )
        if _is_server_running(server):
            _broadcast(server, msg)
        else:
            source.reply(msg)
    except Exception as exc:
        err = RText(f'[MachineState] 完全增量备份 "{name}" 失败: {exc}', RColor.red)
        source.reply(err)
        _log_error(server, f'[MachineState] amake {name} failed: {exc}')
    finally:
        try:
            _resume_server_after_all_backup(server, flush_info)
        finally:
            _end_all_op(op_label)


def _run_all_delete_worker(server, source, name, op_label, kind='all'):
    try:
        gc_count, gc_bytes = delete_all_backup(name, kind)
        source.reply(
            RText(
                f'[MachineState] 已删除完全备份 "{name}" (GC 释放 {gc_count} 个数据块, {format_size(gc_bytes)})',
                RColor.green,
            )
        )
    except Exception as exc:
        source.reply(RText(f'[MachineState] 删除完全备份 "{name}" 失败: {exc}', RColor.red))
    finally:
        _end_all_op(op_label)


def _execute_all_restore(server, name, kind='all'):
    op_label = f'backa {name}'
    ok, reason = _begin_all_op(op_label, allow_during_countdown=True)
    if not ok:
        _broadcast(server, RText(f'[MachineState] 无法执行完全备份回档: {reason}', RColor.red))
        return

    was_running = False
    stopped_for_restore = False
    try:
        # Pre-validate manifest and all required blobs BEFORE stopping the server
        manifest = validate_all_backup(name, kind)
        was_running = _is_server_running(server)
        if was_running:
            _broadcast(
                server,
                RText(f'[MachineState] 倒计时结束，正在停止服务器以安全回档完全备份 "{name}"...', RColor.yellow),
            )
            server.stop()
            server.wait_until_stop()
            stopped_for_restore = True
        else:
            _log_info(server, f'[MachineState] 服务器当前未运行，直接回档完全备份 "{name}"...')

        world_dir = resolve_world_dir(fallback_world_name=manifest.get('world_name'))
        stats = restore_all_backup(name, world_dir, kind)
        _log_info(
            server,
            f'[MachineState] 完全备份 "{name}" 回档完成！'
            f'总文件: {stats["total_files"]} (硬链复用 {stats["hardlinked"]}, 解压恢复 {stats["extracted"]}), '
            f'耗时: {stats["elapsed_s"]:.2f}s',
        )
    except Exception as exc:
        _log_error(server, f'[MachineState] 完全备份 "{name}" 回档失败: {exc}')
        if not stopped_for_restore and _is_server_running(server):
            _broadcast(server, RText(f'[MachineState] 完全备份 "{name}" 回档失败（服务器未受影响）: {exc}', RColor.red))
    finally:
        try:
            if stopped_for_restore:
                _log_info(server, f'[MachineState] 正在重新启动服务器...')
                server.start()
        finally:
            _end_all_op(op_label)


def has_admin_access(source):
    if source.is_console:
        return True
    cfg = _perm_config
    if cfg is None:
        return False
    if source.has_permission(cfg['admin_mcdr_level']):
        return True
    if cfg['allow_mc_op'] and source.is_player and getattr(source, 'player', None):
        return get_mc_op_level(source.player) >= cfg['mc_op_level']
    return False


def has_basic_access(source):
    if source.is_console or has_admin_access(source):
        return True
    return _perm_config is not None and source.has_permission(_perm_config['basic_mcdr_level'])


def can_use_command(source, cmd):
    if _perm_config and cmd in _perm_config['basic_commands']:
        return has_basic_access(source)
    return has_admin_access(source)


def _cmd_req(cmd):
    def _check(src):
        return can_use_command(src, cmd)
    return _check


def _deny_reason(cmd):
    cfg = _perm_config
    if cfg is None:
        return '权限配置加载失败，仅允许控制台操作'
    if cmd in cfg['basic_commands']:
        lv = cfg['basic_mcdr_level']
        label = MCDR_LEVEL_LABELS.get(lv, str(lv))
        return f'权限不足：需要 MCDR {label}({lv}) 及以上权限'
    lv = cfg['admin_mcdr_level']
    label = MCDR_LEVEL_LABELS.get(lv, str(lv))
    if cfg['allow_mc_op']:
        return f'权限不足：需要 Minecraft OP≥{cfg["mc_op_level"]} 或 MCDR {label}({lv}) 及以上权限'
    return f'权限不足：需要 MCDR {label}({lv}) 及以上权限'


def _cmd_deny(cmd):
    def _msg():
        return _deny_reason(cmd)
    return _msg


class _PermLiteral(Literal):
    def __init__(self, name, perm_check):
        super().__init__(name)
        self._perm_check = perm_check

    def _get_suggestions(self, context):
        if not self._perm_check(context.source):
            return []
        return super()._get_suggestions(context)


def _cmd_node(name, perm_key=None):
    key = perm_key or name
    req = _cmd_req(key)
    return _PermLiteral(name, req).requires(req, _cmd_deny(key))


def _caller(source):
    return source.player if source.is_player else None


def _owner(source):
    return source.player if source.is_player else '<console>'


def _execute(source, fn):
    try:
        cmd = fn()
        source.get_server().execute(cmd)
    except ValueError as exc:
        source.reply(RText(f'[MachineState] {exc}', RColor.red))


def _send_help(source):
    if not can_use_command(source, 'help'):
        return source.reply(_deny_reason('help'))
    source.reply(build_help_message(source))


def _on_pmake(source, ctx):
    _execute(
        source,
        lambda: build_pmake_cmd(
            ctx['x1'], ctx['z1'], ctx['x2'], ctx['z2'], ctx['dim'], ctx['name'], _caller(source)
        ),
    )


def _on_make(source, ctx):
    _execute(source, lambda: build_make_cmd(ctx['name'], _caller(source)))


def _on_amake(source, ctx):
    name = ctx['name']
    try:
        _check_name(name)
    except ValueError as exc:
        source.reply(RText(f'[MachineState] {exc}', RColor.red))
        return
    if (_all_manifests_dir() / f'{name}.json.gz').exists() or find_item('all', name) is not None:
        source.reply(RText(f'[MachineState] 完全备份名已存在: {name}', RColor.red))
        return

    op_label = f'amake {name}'
    ok, reason = _begin_all_op(op_label)
    if not ok:
        source.reply(RText(f'[MachineState] {reason}', RColor.red))
        return

    source.reply(RText(f'[MachineState] 开始创建完全增量备份 "{name}"（包含世界与所有玩家数据）...', RColor.yellow))
    worker = threading.Thread(
        target=_run_amake_worker,
        args=(source.get_server(), source, name, op_label),
        name='MachineState-AllBackup',
        daemon=True,
    )
    worker.start()


def _on_jmake(source, ctx):
    if not source.is_player:
        source.reply(RText('[MachineState] !!ms jmake 只能由游戏内玩家执行', RColor.red))
        return
    _execute(source, lambda: build_jmake_cmd(ctx['name'], source.player))


def _on_wand(source, action='toggle'):
    if not source.is_player:
        source.reply(RText('[MachineState] !!ms wand 只能由游戏内玩家执行', RColor.red))
        return
    _execute(source, lambda: build_wand_cmd(action, source.player))


def _on_list(source, kind, page=1):
    source.reply(_format_list_message(kind, page))


def _on_show(source, kind, name):
    source.reply(_format_show_message(kind, name))


def _request_op(source, action, kind, name):
    global _pending_op
    try:
        _check_name(name)
    except ValueError as exc:
        source.reply(RText(f'[MachineState] {exc}', RColor.red))
        return

    if action == 'delete' and kind in ('all', 'region') and re.fullmatch(r'\d+-\d+', name):
        return _range_request(source, 'a' if kind == 'all' else 'j', name)
    if kind == 'auto':
        matches = []
        for k, suffix, color in (
            ('global', 'g', RColor.light_purple),
            ('region', 'j', RColor.aqua),
            ('undo', 'u', RColor.yellow),
            ('all', 'a', RColor.gold),
        ):
            found = find_item(k, name)
            if found is not None:
                matches.append((k, suffix, color, found))
        if len(matches) > 1:
            act_cn = '回档' if action == 'restore' else '删除'
            cmd_prefix = 'back' if action == 'restore' else 'del'
            parts = [RText(f'[MachineState] 多种备份类型中均存在注释 "{name}"，请明确选择避免误操作：\n', RColor.yellow)]
            for idx, (k, suffix, color, _) in enumerate(matches):
                if idx > 0:
                    parts.append(RText('   '))
                cmd = f'!!ms {cmd_prefix}{suffix} {name}'
                parts.append(
                    RText(f'[{act_cn}{_kind_label(k)} {name}]', color, RStyle.bold)
                    .h(f'点击填充 {cmd}')
                    .c(RAction.suggest_command, cmd)
                )
            source.reply(RTextList(*parts))
            return
        if len(matches) == 1:
            kind, _, _, item = matches[0]
        else:
            source.reply(RText(f'[MachineState] 未找到注释为 "{name}" 的备份（可用 !!ms list、!!ms listj、!!ms listu 或 !!ms lista 查看）', RColor.red))
            return
    else:
        item = find_item(kind, name)
        if item is None:
            source.reply(RText(f'[MachineState] 未找到{_kind_label(kind)} "{name}"', RColor.red))
            return

    with _state_lock:
        if _countdown_abort is not None:
            source.reply(RText('[MachineState] 当前已有回档倒计时正在进行，请先使用 !!ms abort 取消', RColor.red))
            return
        if _active_all_op is not None:
            source.reply(RText(f'[MachineState] 当前正在执行完全备份操作 ({_active_all_op})，请稍后再试', RColor.red))
            return
        if (_pending_op and time.monotonic() <= _pending_op['expires_at']
                and (_pending_op['owner'] != _owner(source) or _pending_op['action'] in ('batch', 'retention'))):
            source.reply('已有待确认操作，请先确认或取消')
            return
        _pending_op = {
            'action': action,
            'kind': kind,
            'name': name,
            'created_at': item.get('created_at', 0),
            'caller': _caller(source),
            'owner': _owner(source),
            'expires_at': time.monotonic() + CONFIRM_TIMEOUT_SECONDS,
        }
    source.reply(_format_confirm_prompt(action, kind, name, item.get('created_at', 0)))


def _run_countdown(server, op, abort_event):
    global _countdown_abort, _countdown_meta
    kind = op['kind']
    name = op['name']
    caller = op['caller']
    label = _kind_label(kind)
    restart_hint = '（将重启服务器）' if kind in ('all', 'auto/all') else ''
    try:
        _broadcast(
            server,
            RTextList(
                RText(f'[MachineState] {op["owner"]} 已确认回档{label} ', RColor.yellow),
                RText(name, RColor.gold, RStyle.bold),
                RText(f'{restart_hint}，将在 {COUNTDOWN_SECONDS} 秒后执行！点击 ', RColor.yellow),
                RText('[取消回档 !!ms abort]', RColor.red, RStyle.bold)
                .h('点击取消回档')
                .c(RAction.suggest_command, '!!ms abort'),
            ),
        )
        for remaining in range(COUNTDOWN_SECONDS, 0, -1):
            if remaining <= 5 or remaining == COUNTDOWN_SECONDS:
                _broadcast(
                    server,
                    RTextList(
                        RText(f'[MachineState] {remaining} 秒后回档{label} "{name}"{restart_hint}... ', RColor.gold),
                        RText('[取消]', RColor.red)
                        .h('输入 !!ms abort 取消回档')
                        .c(RAction.suggest_command, '!!ms abort'),
                    ),
                )
            if abort_event.wait(1.0):
                _broadcast(server, RText(f'[MachineState] 回档{label} "{name}" 已取消！', RColor.red))
                return
        if kind in ('all', 'auto/all'):
            _execute_all_restore(server, name, kind)
        else:
            _broadcast(server, RText(f'[MachineState] 倒计时结束，开始回档{label} "{name}"...', RColor.green))
            server.execute(build_back_cmd(kind, name, caller))
    finally:
        with _state_lock:
            if _countdown_abort is abort_event:
                _countdown_abort = None
                _countdown_meta = None


def _on_confirm(source):
    global _pending_op, _countdown_abort, _countdown_meta
    with _state_lock:
        if _countdown_abort is not None:
            source.reply(RText('[MachineState] 回档倒计时已经在进行中，输入 !!ms abort 可取消', RColor.yellow))
            return
        if _active_all_op is not None:
            source.reply(RText(f'[MachineState] 当前正在执行完全备份操作 ({_active_all_op})，请稍后再试', RColor.red))
            return
        if _pending_op is None:
            source.reply(RText('[MachineState] 当前没有待确认的操作', RColor.yellow))
            return
        op = _pending_op
        if op['owner'] != _owner(source):
            source.reply('请由发起人确认操作')
            return
        _pending_op = None
        if time.monotonic() > op['expires_at']:
            source.reply(RText('[MachineState] 确认已超时，请重新发起操作', RColor.red))
            return
        if op['action'] == 'restore':
            abort_event = threading.Event()
            _countdown_abort = abort_event
            _countdown_meta = op
        else:
            abort_event = None

    if op['action'] in ('batch', 'retention'):
        return _confirm_special(source, op)
    if op['action'] == 'delete':
        if op['kind'] in ('all', 'auto/all'):
            op_label = f'dela {op["name"]}'
            ok, reason = _begin_all_op(op_label)
            if not ok:
                source.reply(RText(f'[MachineState] {reason}', RColor.red))
                return
            worker = threading.Thread(
                target=_run_all_delete_worker,
                args=(source.get_server(), source, op['name'], op_label, op['kind']),
                name='MachineState-AllDelete',
                daemon=True,
            )
            worker.start()
            return
        source.get_server().execute(build_del_cmd(op['kind'], op['name'], _caller(source)))
        return

    worker = threading.Thread(
        target=_run_countdown,
        args=(source.get_server(), op, abort_event),
        name='MachineState-RestoreCountdown',
        daemon=True,
    )
    worker.start()


def _on_abort(source):
    global _pending_op
    with _state_lock:
        if _countdown_abort is not None:
            _countdown_abort.set()
            source.reply(RText('[MachineState] 正在取消回档倒计时...', RColor.yellow))
            return
        if _pending_op is not None:
            op = _pending_op
            _pending_op = None
            act_cn = '回档' if op['action'] == 'restore' else '删除'
            source.reply(RText(f'[MachineState] 已取消待确认的{act_cn}操作 ({_kind_label(op["kind"])} "{op["name"]}")', RColor.yellow))
            return
    source.reply(RText('[MachineState] 当前没有可取消的操作', RColor.gray))


def _on_inspect(source, dim, name):
    _execute(source, lambda: build_inspect_cmd(dim, name, _caller(source)))


def _on_restore(source, dim, name):
    _execute(source, lambda: build_restore_cmd(dim, name, _caller(source)))


# Schedules are wall-clock deadlines. The worker serializes calls because the mod accepts one queued command per tick.
KINDS = {'g': 'global', 'j': 'region', 'a': 'all'}
AUTO_HELP = (
    '【自动备份】\n'
    '!!ms auto make 1h / amake 2h  设置全局或完全备份间隔\n'
    '!!ms auto jmake <z1> <x1> <z2> <x2> in <维度> <名称> 5h\n'
    '!!ms auto jmake <名称> 5h  固定当前粘液球选区\n'
    '!!ms auto make off / amake off / jmake off  停止对应类型全部备份任务\n'
    '!!ms auto jmake <名称> off  仅停止指定区域任务\n'
    '!!ms auto list / listj / lista [页码]  自动备份列表\n'
    '!!ms auto del / delg / delj / dela <保留时长>  例如 12h 或 3d，off 停止\n'
    '!!ms auto removeg / removej / removea <备份名>  单独删除自动备份\n'
    '!!ms auto notify [on|off]  查看或切换自动备份与清理的全服广播（默认开启）\n'
    '!!ms auto status  查看任务和下次执行时间\n'
    '!!ms delp / delgp / delj / dela 1-15  按手动列表槽位批量删除，delp 同时处理三类'
)
_jobs_lock = threading.RLock()
_jobs = {}
_notify_enabled = True
_notice_until = {}
_wand_requests = {}
_worker_stop = threading.Event()
_worker_wake = threading.Event()
_replies = {}
_OFF = ('off', 'stop', 'false')


def _job_call(server, command, dimension=None, timeout=120):
    token = uuid.uuid4().hex[:16]
    signal = threading.Event()
    response = {}
    with _state_lock:
        _replies[token] = (signal, response)
    try:
        prefix = f'execute in minecraft:{_resolve_dim(dimension)} run ' if dimension else ''
        server.execute(f'{prefix}mslive job {token} {command}')
        if not signal.wait(timeout):
            raise TimeoutError('等待模组响应超时，请检查服务端日志及模组版本')
        if not response.get('ok'):
            raise RuntimeError(response.get('text', '插件已停止'))
        return response['text']
    finally:
        with _state_lock:
            _replies.pop(token, None)


def _notify_path():
    return _catalog_root / 'auto' / 'notifications.json'


def _load_notify(server):
    global _notify_enabled
    _notify_enabled = True
    path = _notify_path()
    try:
        if path.is_file():
            enabled = json.loads(path.read_text(encoding='utf-8'))['enabled']
            if not isinstance(enabled, bool):
                raise ValueError('enabled 应为布尔值')
            _notify_enabled = enabled
    except (OSError, ValueError, TypeError, KeyError) as exc:
        _log_error(server, f'[MachineState] 广播设置读取失败，已使用默认开启状态: {exc}')


def _notify_command(source, enabled=None):
    global _notify_enabled
    with _jobs_lock:
        if enabled is not None:
            try:
                _write_json_atomic(_notify_path(), {'enabled': enabled})
            except OSError as exc:
                source.reply(RText(f'[MachineState] 无法保存广播设置: {exc}', RColor.red))
                return
            _notify_enabled = enabled
            _worker_wake.set()
        state = '开启' if _notify_enabled else '关闭'
    source.reply(f'[MachineState] 自动备份和清理的全服广播已{state}。使用 !!ms auto notify on/off 切换。')


def _auto_broadcast(server, text, color):
    if not _notify_enabled:
        return
    try:
        _broadcast(server, RText('[MachineState] ' + text, color))
    except Exception as exc:
        # Chat transport errors must never cause a completed backup to be retried.
        _log_error(server, f'[MachineState] 发送自动任务广播失败: {exc}')


def _job_label(key):
    if key.startswith('jmake:'):
        return f'自动区域备份「{key[6:]}」'
    if key in ('delg', 'delj', 'dela'):
        return '自动清理' + _kind_label(KINDS[key[-1]])
    return '自动完全备份' if key == 'amake' else '自动全局备份'


def _notify_success(server, key, job, result, elapsed):
    if not _notify_enabled:
        return
    if key.startswith('del'):
        if result:
            kind = _kind_label(KINDS[key[-1]])
            _auto_broadcast(server, f'已自动清理 {_retention_text(job["period"])}前的 {result} 个{kind}。', RColor.green)
        return
    kind = {'make': 'global', 'amake': 'all'}.get(key, 'region')
    message = f'{_job_label(key)}完成！耗时 {elapsed:.2f} 秒'
    try:
        item = find_item('auto/' + kind, result)
        if item and isinstance(item.get('size_bytes'), int):
            metric = '快照大小' if kind == 'region' else '新增'
            message += f'，{metric} {format_size(item["size_bytes"])}'
    except Exception as exc:
        _log_error(server, f'[MachineState] 广播读取备份大小失败: {exc}')
    _auto_broadcast(server, message, RColor.green)


def _jobs_path():
    return _catalog_root / 'auto' / 'schedules.json'


def _update_jobs(changes):
    with _jobs_lock:
        updated = _jobs.copy()
        for key, job in changes.items():
            if job is None:
                updated.pop(key, None)
            else:
                updated[key] = job
        _write_json_atomic(_jobs_path(), updated)
        for key in changes:
            _notice_until.pop(key, None)
        _jobs.clear()
        _jobs.update(updated)
        _worker_wake.set()


def _duration(text, units):
    match = re.fullmatch(r'([1-9]\d{0,4})([' + units + '])', text.lower())
    if not match:
        raise ValueError('时间格式应为正整数加单位，例如 ' + ('12h 或 3d，输入 off 停止清理' if units == 'hd' else '1h、30m、1d'))
    return int(match[1]) * {'m': 60, 'h': 3600, 'd': 86400}[match[2]]


def _retention_text(period):
    return period[:-1] + (' 小时' if period[-1].lower() == 'h' else ' 天')


def _set_timer(source, key, duration, **fields):
    if duration in _OFF:
        _update_jobs({key: None})
        source.reply(f'[MachineState] 已停止 {key}，保留已有备份')
        return
    seconds = _duration(duration, 'mhd')
    due = time.time() + seconds
    _update_jobs({key: dict(fields, interval=seconds, period=duration, due=due)})
    source.reply(f'[MachineState] {key} 每 {duration} 执行一次，首次执行 {format_time(due * 1000)}'
                 + _area_text(fields))


def _area_text(job):
    if 'coords' not in job:
        return ''
    x1, z1, x2, z2 = job['coords']
    return f'  {_dim_cn(job["dim"])} XZ ({x1},{z1}) → ({x2},{z2})'


def _status(source):
    lines = ['【自动备份与清理任务】', '全服广播：' + ('开启' if _notify_enabled else '关闭')]
    with _jobs_lock:
        for key, job in sorted(_jobs.items()):
            desc = f'保留 {job["period"]}' if key.startswith('del') else f'每 {job["period"]}'
            lines.append(f'{key}  {desc}  下次 {format_time(job["due"] * 1000)}'
                         + _area_text(job) + (f'  上次失败 {job["error"]}' if job.get('error') else ''))
    if len(lines) == 2:
        lines.append('暂无自动任务。输入 !!ms auto help 查看用法。')
    source.reply('\n'.join(lines))


def _save_area_timer(source, name, duration, dim, coords):
    x1, z1, x2, z2 = map(_check_coord, coords)
    dx, dz = abs(x2 - x1) + 1, abs(z2 - z1) + 1
    dim = _resolve_dim(dim)
    if max(dx, dz) > 4096 or dx * dz * (384 if dim == 'overworld' else 256) > 268435456:
        raise ValueError('选区超出区域快照大小限制')
    _set_timer(source, 'jmake:' + _check_name(name), duration, dim=dim, coords=[x1, z1, x2, z2])


def _wand_timer(source, name, duration, token):
    try:
        text = _job_call(source.get_server(), 'selection ' + _check_player(source.player), timeout=15)
        op, dim, *coords = text.split()
        if op != 'selection' or len(coords) != 4:
            raise ValueError('选区响应错误')
        with _jobs_lock:
            if _wand_requests.get(name) is token:
                _save_area_timer(source, name, duration, dim.removeprefix('minecraft:'), coords)
    except Exception as exc:
        if _wand_requests.get(name) is token:
            source.reply(RText(f'[MachineState] 设置选区失败: {exc}', RColor.red))
    finally:
        with _jobs_lock:
            if _wand_requests.get(name) is token:
                _wand_requests.pop(name)


def _auto_set(source, action, raw):
    try:
        parts = raw.split()
        if action in ('make', 'amake') and len(parts) == 1:
            return _set_timer(source, action, parts[0])
        if action == 'jmake':
            if len(parts) == 1 and parts[0] in _OFF:
                with _jobs_lock:
                    keys = [key for key in _jobs if key.startswith('jmake:')]
                    _update_jobs(dict.fromkeys(keys))
                    _wand_requests.clear()
                source.reply(f'[MachineState] 已停止全部自动区域备份任务（{len(keys)} 个），保留已有备份。')
                return
            if len(parts) == 8 and parts[4] == 'in':
                z1, x1, z2, x2, _, dim, name, duration = parts
                with _jobs_lock:
                    _save_area_timer(source, name, duration, dim, [x1, z1, x2, z2])
                    _wand_requests.pop(name, None)
                return
            if len(parts) == 2:
                name, duration = parts
                _check_name(name)
                if duration in _OFF:
                    with _jobs_lock:
                        _wand_requests.pop(name, None)
                        return _set_timer(source, 'jmake:' + name, duration)
                _duration(duration, 'mhd')
                if not source.is_player:
                    raise ValueError('粘液球选区需要由游戏内玩家设置，控制台请指定坐标')
                token = object()
                with _jobs_lock:
                    _wand_requests[name] = token
                threading.Thread(target=_wand_timer, args=(source, name, duration, token), daemon=True).start()
                return
        if action in ('del', 'delg', 'delj', 'dela') and len(parts) == 1:
            keys = ['del' + k for k in KINDS] if action == 'del' else [action]
            if parts[0] in _OFF:
                _update_jobs(dict.fromkeys(keys))
                source.reply(f'[MachineState] 已停止自动清理 {action}')
                return
            _duration(parts[0], 'hd')
            age = _retention_text(parts[0])
            desc = '、'.join(_kind_label(KINDS[k[-1]]) for k in keys)
            return _queue_special(source, 'retention', f'自动清理 {desc}（保留 {age}）',
                                  f'确认后立即删除超过 {age}的自动备份，此后每小时检查。手动备份和 Undo 保留。'
                                  f'停止用 !!ms auto {action} off', keys=keys, period=parts[0])
        raise ValueError(AUTO_HELP)
    except (ValueError, OSError) as exc:
        source.reply(RText(f'[MachineState] {exc}', RColor.red))


def _delete_selected(server, kind, selected):
    if not selected:
        return
    if kind in ('all', 'auto/all'):
        _delete_full_batch(kind, selected)
        return
    action = {'region': 'rdelmany', 'global': 'gdelmany',
              'auto/region': 'auto rdelmany', 'auto/global': 'auto gdelmany'}[kind]
    pairs = [f'{_check_name(name)}:{int(created)}' for name, created in selected.items()]
    for i in range(0, len(pairs), 100):
        _job_call(server, action + ' ' + ' '.join(pairs[i:i + 100]))


def _run_job(server, key, job, now):
    if key in ('delg', 'delj', 'dela'):
        kind = 'auto/' + KINDS[key[-1]]
        cutoff = int((now - _duration(job['period'], 'hd')) * 1000)
        selected = {row['name']: row['created_at'] for row in load_catalog(kind)
                    if 0 < row.get('created_at', 0) < cutoff}
        _delete_selected(server, kind, selected)
        return len(selected)
    suffix = time.strftime('%Y%m%d-%H%M%S', time.localtime(now)) + '-' + uuid.uuid4().hex[:6]
    if key == 'amake':
        flush = _flush_server_for_all_backup(server)
        try:
            world = resolve_world_dir(hint_world_dir=flush.get('world'))
            stats = create_all_backup('amake-' + suffix, world, tick=flush['tick'], kind='auto/all')
            return stats['name']
        finally:
            _resume_server_after_all_backup(server, flush)
    if key == 'make':
        name = 'make-' + suffix
        result = _job_call(server, 'auto make ' + name)
        if result.startswith('skipped'):
            raise RuntimeError(result)
        _log_info(server, f'[MachineState] {result}')
        return name
    if key.startswith('jmake:'):
        name = _check_name(key[6:])[:24] + '-' + suffix
        x1, z1, x2, z2 = map(_check_coord, job['coords'])
        result = _job_call(server, f'auto pmake {name} {x1} {z1} {x2} {z2}', job['dim'])
        _log_info(server, f'[MachineState] {result}')
        return name
    raise ValueError('无法识别的任务')


def _auto_cycle(server, stop):
    with _jobs_lock:
        tasks = sorted(_jobs.items(), key=lambda pair: pair[1]['due'])
    for key, job in tasks:
        now = time.time()
        backup = not key.startswith('del')
        lead = AUTO_NOTICE_SECONDS if backup and _notify_enabled else 0
        if stop.is_set() or not _is_server_running(server):
            return
        if job['due'] > now + lead:
            continue
        with _state_lock:
            if (_pending_op and time.monotonic() <= _pending_op['expires_at']) or _active_all_op or _countdown_abort:
                return
        with _jobs_lock:
            if _jobs.get(key) is not job:
                continue
            # Keep pre-notices in memory only. Simultaneous jobs share the warning window.
            warn = lead > 0 and key not in _notice_until
            if warn:
                _notice_until[key] = now + lead
            ready = max(job['due'], _notice_until.get(key, 0))
        if warn:
            _auto_broadcast(server, f'将在 {lead} 秒后执行{_job_label(key)}。', RColor.yellow)
        if now < ready:
            continue
        label = 'auto ' + key
        if not _begin_all_op(label)[0]:
            return
        try:
            if backup:
                _auto_broadcast(server, f'正在执行{_job_label(key)}…', RColor.aqua)
            started = time.monotonic()
            result = _run_job(server, key, job, now)
            elapsed = time.monotonic() - started
            _log_info(server, f'[MachineState] {label} 完成 {result} ({elapsed:.2f}s)')
            interval = job['interval']
            due = job['due'] + (1 + max(0, int((time.time() - job['due']) // interval))) * interval
            updated = dict(job, due=due, error='')
        except Exception as exc:
            _log_error(server, f'[MachineState] {label} 失败: {exc}')
            retry = min(job['interval'], 300)
            updated = dict(job, due=time.time() + retry, error=str(exc)[:180])
            if not stop.is_set():
                _auto_broadcast(server, f'{_job_label(key)}失败，{retry // 60} 分钟后重试。详情见 !!ms auto status', RColor.red)
        else:
            if not stop.is_set():
                _notify_success(server, key, job, result, elapsed)
        finally:
            _end_all_op(label)
        with _jobs_lock:
            if _jobs.get(key) is job and not stop.is_set():
                _update_jobs({key: updated})


def _auto_wait():
    # Wake precisely for either the 10-second warning or the deadline, even between polling ticks.
    with _jobs_lock:
        now = time.time()
        delay = 10.0
        for key, job in _jobs.items():
            deadline = job['due']
            if key in _notice_until:
                deadline = max(deadline, _notice_until[key])
            elif _notify_enabled and not key.startswith('del'):
                deadline -= AUTO_NOTICE_SECONDS
            if deadline <= now:
                delay = min(delay, 1.0)
            else:
                delay = min(delay, deadline - now)
        return delay


def _auto_loop(server, stop, wake):
    while not stop.is_set():
        wake.clear()
        try:
            _auto_cycle(server, stop)
        except Exception as exc:
            _log_error(server, f'[MachineState] 调度失败: {exc}')
        wake.wait(_auto_wait())


def _start_jobs(server):
    global _worker_stop, _worker_wake
    _worker_stop.set()
    _worker_wake.set()
    with _jobs_lock:
        _jobs.clear()
        _notice_until.clear()
        _load_notify(server)
        if _jobs_path().is_file():
            jobs = json.loads(_jobs_path().read_text(encoding='utf-8'))
            if not isinstance(jobs, dict):
                raise ValueError('自动任务设置格式错误')
            _jobs.update(jobs)
        _worker_stop, _worker_wake = threading.Event(), threading.Event()
        threading.Thread(target=_auto_loop, args=(server, _worker_stop, _worker_wake),
                         name='MachineState-Auto', daemon=True).start()


def _queue_special(source, action, name, detail, **extra):
    global _pending_op
    with _state_lock:
        if _countdown_abort is not None or _active_all_op is not None or (
                _pending_op and _pending_op['expires_at'] > time.monotonic()):
            source.reply('已有任务或待确认操作，请稍后重试或先用 !!ms abort 取消。')
            return
        _pending_op = dict(extra, action=action, kind='batch', name=name, owner=_owner(source),
                           expires_at=time.monotonic() + CONFIRM_TIMEOUT_SECONDS)
    source.reply(RTextList(
        RText(f'[MachineState] {name}\n{detail}\n', RColor.yellow),
        RText('!!ms confirm', RColor.green).c(RAction.suggest_command, '!!ms confirm'),
        RText(' 确认，或 '),
        RText('!!ms abort', RColor.red).c(RAction.suggest_command, '!!ms abort'),
        RText(' 取消（60 秒内有效）'),
    ))


def _range_request(source, suffix, raw):
    match = re.fullmatch(r'([1-9]\d{0,8})-([1-9]\d{0,8})', raw)
    if not match or int(match[1]) > int(match[2]):
        source.reply('请输入有效的列表序号范围，例如 1-15')
        return
    start, end = int(match[1]), int(match[2])
    kinds = [KINDS[suffix]] if suffix else KINDS.values()
    selected = {}
    lines = []
    for kind in kinds:
        rows = load_catalog(kind)[start - 1:end]
        if not rows:
            continue
        if any(not NAME_RE.fullmatch(str(row.get('name', ''))) or not isinstance(row.get('created_at'), int)
               for row in rows):
            source.reply('列表数据不完整，已取消删除')
            return
        selected[kind] = {row['name']: row['created_at'] for row in rows}
        preview = '、'.join(list(selected[kind])[:15])
        lines.append(f'{_kind_label(kind)} {len(rows)} 个：{preview}' + ('…' if len(rows) > 15 else ''))
    if not selected:
        source.reply('指定的手动备份列表中没有这些槽位')
        return
    _queue_special(source, 'batch', f'按槽位删除手动备份 {start}-{end}', '\n'.join(lines), selected=selected)


def _batch_worker(source, op, label):
    server = source.get_server()
    finished = []
    try:
        for kind, selected in op['selected'].items():
            current = {item['name']: item.get('created_at') for item in load_catalog(kind)}
            if any(current.get(name) != ts for name, ts in selected.items()):
                raise ValueError('待删除备份已经变化，请重新查看列表')
        for kind, selected in op['selected'].items():
            _delete_selected(server, kind, selected)
            finished.append(f'{_kind_label(kind)} {len(selected)} 个')
        source.reply('[MachineState] 已删除 ' + '、'.join(finished))
    except Exception as exc:
        source.reply(RText(f'[MachineState] 批量删除中止，已完成 {finished}，请核对列表。{exc}', RColor.red))
    finally:
        _end_all_op(label)


def _confirm_special(source, op):
    if op['action'] == 'retention':
        try:
            _update_jobs({key: dict(period=op['period'], due=time.time(), interval=3600)
                          for key in op['keys']})
            source.reply(f'[MachineState] 已启用{op["name"]}，用 !!ms auto status 查看。')
        except OSError as exc:
            source.reply(f'[MachineState] 清理策略保存失败: {exc}')
        return
    label = op['name']
    ok, reason = _begin_all_op(label)
    if not ok:
        source.reply(reason)
        return
    threading.Thread(target=_batch_worker, args=(source, op, label),
                     name='MachineState-RangeDelete', daemon=True).start()


def _auto_action(source, action, suffix, value):
    kind = 'auto/' + KINDS[suffix]
    if action == 'show':
        return _on_show(source, kind, value)
    return _request_op(source, 'restore' if action == 'back' else 'delete', kind, value)


def _auto_commands():
    root = _cmd_node('auto').runs(_status)
    root.then(Literal('help').runs(lambda src: src.reply(AUTO_HELP)))
    root.then(Literal('status').runs(_status))
    root.then(Literal('notify').runs(lambda src: _notify_command(src))
              .then(Literal('on').runs(lambda src: _notify_command(src, True)))
              .then(Literal('off').runs(lambda src: _notify_command(src, False))))
    for action in ('del', 'delg', 'delj', 'dela'):
        root.then(Literal(action)
                  .runs(lambda src, ctx, a=action: src.reply(
                      f'!!ms auto {a} <保留时长>，例如 12h 清理 12 小时前的自动备份，3d 清理 3 天前的自动备份。off 停止清理。'))
                  .then(Text('保留时长').suggests(lambda: ['1h', '6h', '12h', '24h', '1d', '3d', '7d', 'off'])
                        .runs(lambda src, ctx, a=action: _auto_set(src, a, ctx['保留时长']))))
    for action in ('make', 'amake', 'jmake'):
        root.then(Literal(action).then(
            GreedyText('args').suggests(lambda src, ctx, a=action: ['off'] if a == 'jmake' else ['1h', '2h', 'off'])
            .runs(lambda src, ctx, a=action: _auto_set(src, a, ctx['args']))
        ))
    for suffix, scope in KINDS.items():
        kind = 'auto/' + scope
        root.then(Literal('list' + ('' if suffix == 'g' else suffix))
                  .runs(lambda src, ctx, k=kind: _on_list(src, k))
                  .then(Integer('page').runs(lambda src, ctx, k=kind: _on_list(src, k, ctx['page']))))
        for action in ('show', 'back', 'remove'):
            root.then(Literal(action + suffix).then(
                Text('name').suggests(lambda src, ctx, k=kind: [row['name'] for row in load_catalog(k)])
                .runs(lambda src, ctx, a=action, s=suffix: _auto_action(src, a, s, ctx['name']))
            ))
    return root


def build_command_tree():
    root = (
        Literal('!!ms')
        .requires(has_basic_access, lambda: _deny_reason('help'))
        .runs(_send_help)
        .on_error(UnknownCommand, lambda src, err: src.reply(RText('未知子命令，输入 !!ms help 查看使用示例', RColor.red)), handled=True)
        .on_error(UnknownArgument, lambda src, err: src.reply(RText(f'参数格式错误: {err}，输入 !!ms help 查看使用示例', RColor.red)), handled=True)
        .then(_cmd_node('help').runs(_send_help))
        .then(_auto_commands())
        .then(
            _cmd_node('list')
            .runs(lambda src: _on_list(src, 'global', 1))
            .then(Integer('page').runs(lambda src, ctx: _on_list(src, 'global', ctx['page'])))
        )
        .then(
            _cmd_node('listu')
            .runs(lambda src: _on_list(src, 'undo', 1))
            .then(Integer('page').runs(lambda src, ctx: _on_list(src, 'undo', ctx['page'])))
        )
        .then(_cmd_node('backu').then(
            Text('name').suggests(_suggest_undo_names).runs(lambda src, ctx: _request_op(src, 'restore', 'undo', ctx['name']))
        ))
        .then(_cmd_node('delu').then(
            Text('name').suggests(_suggest_undo_names).runs(lambda src, ctx: _request_op(src, 'delete', 'undo', ctx['name']))
        ))
        .then(_cmd_node('showu').then(
            Text('name').suggests(_suggest_undo_names).runs(lambda src, ctx: _on_show(src, 'undo', ctx['name']))
        ))
        .then(
            _cmd_node('listj')
            .runs(lambda src: _on_list(src, 'region', 1))
            .then(Integer('page').runs(lambda src, ctx: _on_list(src, 'region', ctx['page'])))
        )
        .then(
            _cmd_node('lista')
            .runs(lambda src: _on_list(src, 'all', 1))
            .then(Integer('page').runs(lambda src, ctx: _on_list(src, 'all', ctx['page'])))
        )
        .then(
            _cmd_node('back').then(
                Text('name').suggests(_suggest_all_names).runs(lambda src, ctx: _request_op(src, 'restore', 'auto', ctx['name']))
            )
        )
        .then(
            _cmd_node('backg').then(
                Text('name').suggests(_suggest_global_names).runs(lambda src, ctx: _request_op(src, 'restore', 'global', ctx['name']))
            )
        )
        .then(
            _cmd_node('backj').then(
                Text('name').suggests(_suggest_region_names).runs(lambda src, ctx: _request_op(src, 'restore', 'region', ctx['name']))
            )
        )
        .then(
            _cmd_node('backa').then(
                Text('name').suggests(_suggest_full_names).runs(lambda src, ctx: _request_op(src, 'restore', 'all', ctx['name']))
            )
        )
        .then(
            _cmd_node('del').then(
                Text('name').suggests(_suggest_all_names).runs(lambda src, ctx: _request_op(src, 'delete', 'auto', ctx['name']))
            )
        )
        .then(
            _cmd_node('delg').then(
                Text('name').suggests(_suggest_global_names).runs(lambda src, ctx: _request_op(src, 'delete', 'global', ctx['name']))
            )
        )
        .then(
            _cmd_node('delj').then(
                Text('name').suggests(_suggest_region_names).runs(lambda src, ctx: _request_op(src, 'delete', 'region', ctx['name']))
            )
        )
        .then(
            _cmd_node('dela').then(
                Text('name').suggests(_suggest_full_names).runs(lambda src, ctx: _request_op(src, 'delete', 'all', ctx['name']))
            )
        )
        .then(
            _cmd_node('showg').then(
                Text('name').suggests(_suggest_global_names).runs(lambda src, ctx: _on_show(src, 'global', ctx['name']))
            )
        )
        .then(
            _cmd_node('showj').then(
                Text('name').suggests(_suggest_region_names).runs(lambda src, ctx: _on_show(src, 'region', ctx['name']))
            )
        )
        .then(
            _cmd_node('showa').then(
                Text('name').suggests(_suggest_full_names).runs(lambda src, ctx: _on_show(src, 'all', ctx['name']))
            )
        )
        .then(_cmd_node('confirm').runs(_on_confirm))
        .then(_cmd_node('abort').runs(_on_abort))
        .then(
            _cmd_node('pmake').then(
                Integer('x1').then(
                    Integer('z1').then(
                        Integer('x2').then(
                            Integer('z2').then(
                                Literal('in').then(
                                    Text('dim')
                                    .suggests(lambda: ['0', '-1', '1'])
                                    .then(Text('name').runs(_on_pmake))
                                )
                            )
                        )
                    )
                )
            )
        )
        .then(_cmd_node('make').then(Text('name').runs(_on_make)))
        .then(_cmd_node('amake').then(Text('name').runs(_on_amake)))
        .then(_cmd_node('jmake').then(Text('name').runs(_on_jmake)))
        .then(
            _cmd_node('wand')
            .runs(lambda src: _on_wand(src, 'toggle'))
            .then(Literal('on').runs(lambda src: _on_wand(src, 'on')))
            .then(Literal('off').runs(lambda src: _on_wand(src, 'off')))
            .then(Literal('clear').runs(lambda src: _on_wand(src, 'clear')))
            .then(Literal('info').runs(lambda src: _on_wand(src, 'info')))
        )
    )
    for cmd, suffix in (('delp', ''), ('delgp', 'g'), ('deljp', 'j'), ('delap', 'a')):
        root.then(_cmd_node(cmd).then(Text('range').runs(
            lambda src, ctx, s=suffix: _range_request(src, s, ctx['range']))))
    for dim in ('overworld', 'the_nether', 'the_end'):
        def _make_dim_node(d):
            def _dim_req(src):
                return can_use_command(src, 'inspect') or can_use_command(src, 'restore')

            return (
                _PermLiteral(d, _dim_req)
                .requires(_dim_req, _cmd_deny('restore'))
                .then(_cmd_node('inspect').then(Text('id').runs(lambda src, ctx, dd=d: _on_inspect(src, dd, ctx['id']))))
                .then(
                    _cmd_node('restore').then(
                        Text('id').then(
                            Literal('CONFIRM').runs(lambda src, ctx, dd=d: _on_restore(src, dd, ctx['id']))
                        )
                    )
                )
            )

        root.then(_make_dim_node(dim))
    return root


def on_info(server, info):
    if getattr(info, 'is_user', False):
        return
    content = str(getattr(info, 'content', '') or '')
    match = re.search(r'\[MachineState\] JOB_(OK|FAIL) ([0-9a-f]{16}) (.*)$', content)
    with _state_lock:
        if match and match[2] in _replies:
            signal, response = _replies[match[2]]
            response.update(ok=match[1] == 'OK', text=match[3])
            signal.set()
            return
        state = _flush_state
    if state is None:
        return

    m_ok = AFLUSH_OK_RE.search(content)
    if m_ok and m_ok.group(1) == state['token']:
        state['ok'] = True
        state['tick'] = int(m_ok.group(2))
        state['world'] = m_ok.group(3).strip()
        state['event'].set()
        return

    m_fail = AFLUSH_FAIL_RE.search(content)
    if m_fail and m_fail.group(1) == state['token']:
        state['error'] = (m_fail.group(2) or '服务端落盘失败').strip()
        state['event'].set()
        return

    if state['mode'] == 'mod':
        if '[MachineState] MachineState busy' in content:
            state['error'] = '服务端 MachineState 正在执行其他任务，请稍后再试'
            state['event'].set()
            return
        if '[MachineState] mslive pmake' in content or 'Unknown or incomplete command' in content or 'Unknown command' in content:
            state['fallback'] = True
            state['event'].set()
            return
    elif state['mode'] == 'vanilla':
        if 'Saved the game' in content or '已保存游戏' in content:
            state['vanilla_saved'].set()
            return


def on_load(server, old_module):
    reset_runtime_state()
    try:
        cfg = server.get_mcdr_config()
        working_dir = cfg.get('working_directory', 'server') if isinstance(cfg, dict) else 'server'
    except Exception:
        working_dir = 'server'
    set_server_working_dir(working_dir)
    set_catalog_root(Path(working_dir) / 'machine-state')
    try:
        try:
            loaded = server.load_config_simple('config.json', failure_policy='raise')
        except FileNotFoundError:
            loaded = DEFAULT_CONFIG
            server.save_config_simple(loaded, file_name='config.json')
        if not isinstance(loaded, dict) or 'permissions' not in loaded:
            raise ValueError('config.json 缺少 permissions')
        set_permission_config(loaded)
    except Exception as exc:
        # Never silently restore OP access or guest permissions on a bad config.
        global _perm_config
        _perm_config = None
        _log_error(server, f'[MachineState] 权限配置加载失败，仅允许控制台操作，请修复后重载插件: {exc}')
    if _all_manifests_dir().is_dir() and not (_all_root() / 'catalog.json').is_file():
        try:
            _rebuild_all_catalog()
        except Exception:
            pass
    server.register_help_message('!!ms', '机器运行态备份与选区工具，输入 !!ms help 查看示例')
    server.register_command(build_command_tree())
    try:
        if _all_manifests_dir('auto/all').is_dir() and not (_all_root('auto/all') / 'catalog.json').is_file():
            _rebuild_all_catalog('auto/all')
        _start_jobs(server)
    except Exception as exc:
        _log_error(server, f'[MachineState] 自动任务加载失败: {exc}')


def on_unload(server):
    reset_runtime_state()
