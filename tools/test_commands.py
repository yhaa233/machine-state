import json
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import Mock, patch
import threading
from mcdreforged.api.all import PermissionLevel, RequirementNotMet
import mcdr.machine_state as ms
from mcdr.machine_state import build_command_tree, on_load, translate


class _SyncInvoker:
    def invoke_sync(self, callback, args):
        return callback(*args)


def _run_tree(tree, src, command):
    invoker = _SyncInvoker()
    # MCDR 2.12 executes inline. Newer releases may return scheduled callbacks.
    for exe in tree._entry_execute(src, command) or ():
        exe.scheduled_callback.invoke(invoker)


def _make_source(is_console=False, is_player=False, player=None, perm=PermissionLevel.ADMIN):
    src = Mock()
    src.is_console = is_console
    src.is_player = is_player
    src.player = player
    src.has_permission.side_effect = lambda lv: perm >= lv
    server = Mock()
    src.get_server.return_value = server
    return src, server


class Commands(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.server_dir = Path(self._tmp.name) / 'server'
        self.server_dir.mkdir(parents=True, exist_ok=True)
        self.root = self.server_dir / 'machine-state'
        ms.set_server_working_dir(self.server_dir)
        ms.set_catalog_root(self.root)
        ms.reset_runtime_state()
        self._orig_countdown = ms.COUNTDOWN_SECONDS

    def _create_sample_world(self, world_name='world2'):
        (self.server_dir / 'server.properties').write_text(
            f'# server config\nlevel-name={world_name}\n', encoding='utf-8'
        )
        world = self.server_dir / world_name
        (world / 'region').mkdir(parents=True, exist_ok=True)
        (world / 'DIM-1' / 'region').mkdir(parents=True, exist_ok=True)
        (world / 'playerdata').mkdir(parents=True, exist_ok=True)
        (world / 'advancements').mkdir(parents=True, exist_ok=True)
        (world / 'stats').mkdir(parents=True, exist_ok=True)
        (world / 'data').mkdir(parents=True, exist_ok=True)
        (world / 'datapacks').mkdir(parents=True, exist_ok=True)

        (world / 'level.dat').write_bytes(b'LEVEL-DAT-V1')
        (world / 'region' / 'r.0.0.mca').write_bytes(b'OVERWORLD-REGION-0-0' * 100)
        (world / 'DIM-1' / 'region' / 'r.0.0.mca').write_bytes(b'NETHER-REGION-0-0' * 50)
        (world / 'playerdata' / 'uuid-alex.dat').write_bytes(b'ALEX-INVENTORY-V1')
        (world / 'advancements' / 'uuid-alex.json').write_text('{"done":true}', encoding='utf-8')
        (world / 'stats' / 'uuid-alex.json').write_text('{"mined":42}', encoding='utf-8')
        (world / 'data' / 'scoreboard.dat').write_bytes(b'SCOREBOARD-V1')
        (world / 'session.lock').write_bytes(b'LOCK')
        return world

    def _wait_all_idle(self, timeout=5.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            with ms._state_lock:
                if ms._active_all_op is None and ms._countdown_abort is None:
                    return
            time.sleep(0.02)
        self.fail('Timed out waiting for background all-backup operation to finish')

    def tearDown(self):
        ms.COUNTDOWN_SECONDS = self._orig_countdown
        ms.reset_runtime_state()
        self._tmp.cleanup()

    def _write_ops(self, entries):
        ops_path = self.server_dir / 'ops.json'
        ops_path.write_text(json.dumps(entries), encoding='utf-8')
        # Ensure mtime advances on filesystems with coarse timestamp granularity
        st = ops_path.stat()
        os_utime_ns = st.st_mtime_ns + 1_000_000
        import os
        os.utime(ops_path, ns=(os_utime_ns, os_utime_ns))

    def _write_catalog(self, kind, items):
        d = self.root / kind
        d.mkdir(parents=True, exist_ok=True)
        (d / 'catalog.json').write_text(json.dumps({'type': kind, 'items': items}), encoding='utf-8')

    def test_registration(self):
        server = Mock()
        server.load_config_simple.side_effect = FileNotFoundError()
        server.get_mcdr_config.return_value = {'working_directory': str(self.root)}
        on_load(server, None)
        server.register_command.assert_called_once()
        server.register_help_message.assert_called_once()
        server.save_config_simple.assert_called_once_with(ms.DEFAULT_CONFIG, file_name='config.json')
        self.assertEqual(ms._perm_config['admin_mcdr_level'], 3)

    def test_pmake_make_jmake_wand(self):
        self.assertEqual(
            translate('pmake -12 -1 12 30 in 0 1'),
            'execute in minecraft:overworld run mslive pmake 1 -12 -1 12 30',
        )
        self.assertEqual(
            translate('pmake 0 0 15 15 in -1 nether_1', player='Steve'),
            'execute in minecraft:the_nether run mslive @Steve pmake nether_1 0 0 15 15',
        )
        self.assertEqual(translate('make 1'), 'mslive make 1')
        self.assertEqual(translate('jmake 1', player='Steve'), 'mslive @Steve jmake Steve 1')
        self.assertEqual(translate('wand off', player='Steve'), 'mslive @Steve wand Steve off')
        self.assertEqual(translate('backg 1', player='Steve'), 'mslive @Steve gback 1')
        self.assertEqual(translate('backj 1', player='Steve'), 'mslive @Steve rback 1')
        self.assertEqual(translate('delg 1', player='Steve'), 'mslive @Steve gdel 1')
        self.assertEqual(translate('delj 1', player='Steve'), 'mslive @Steve rdel 1')

    def test_invalid(self):
        for bad in [
            'overworld restore test',
            'overworld inspect ../../foo',
            'pmake 1 2 3 4 in 99 a',
            'pmake 1 2 3 4 at 0 a',
            'list\nstop',
            'pmake 1 2 3 ~ in 0 a',
            'jmake 1',
            'wand off',
        ]:
            with self.assertRaises(ValueError, msg=f'Should fail: {bad}'):
                translate(bad)

    def test_list_and_listj_separated(self):
        now_ms = int(time.time() * 1000)
        self._write_catalog('global', [
            {'name': 'g1', 'created_at': now_ms, 'size_bytes': 36864, 'tick': 100,
             'active_chunks': 49, 'total_chunks': 49, 'new_blobs': 49, 'reused_blobs': 0,
             'dimensions': ['minecraft:overworld']}
        ])
        self._write_catalog('region', [
            {'name': 'r1', 'created_at': now_ms, 'size_bytes': 12288, 'tick': 200,
             'dimension': 'minecraft:overworld', 'lo': [0, -64, 0], 'hi': [15, 319, 15]}
        ])
        tree = build_command_tree()
        src, _ = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)

        _run_tree(tree, src, '!!ms list')
        global_plain = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('【全局备份】', global_plain)
        self.assertIn('注释: g1', global_plain)
        self.assertIn('[▷]', global_plain)
        self.assertIn('[x]', global_plain)
        self.assertNotIn('注释: r1', global_plain)

        _run_tree(tree, src, '!!ms listj')
        region_plain = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('【区域备份】', region_plain)
        self.assertIn('注释: r1', region_plain)
        self.assertNotIn('注释: g1', region_plain)

    def test_undo_catalog_and_commands(self):
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex')
        _run_tree(tree, src, '!!ms listu')
        self.assertIn('暂无 Undo', src.reply.call_args[0][0].to_plain_text())
        self._write_catalog('region', [{'name': 'undo-manual'}])
        self._write_catalog('undo/region', [{'name': 'undo-r1', 'created_at': 1000}])
        self._write_catalog('undo/global', [{'name': 'undo-g1', 'created_at': 2000, 'total_chunks': 2}])
        _run_tree(tree, src, '!!ms listu 1')
        msg = src.reply.call_args[0][0].to_plain_text()
        self.assertLess(msg.index('undo-g1'), msg.index('undo-r1'))
        self.assertIn('[全局]', msg)
        self.assertIn('[区域]', msg)
        self.assertNotIn('undo-manual', msg)
        for cmd in ['list', 'listj', 'lista']:
            _run_tree(tree, src, '!!ms ' + cmd)
            msg = src.reply.call_args[0][0].to_plain_text()
            self.assertNotIn('undo-g1', msg)
            self.assertNotIn('undo-r1', msg)
        _run_tree(tree, src, '!!ms showu undo-g1')
        self.assertIn('全局备份', src.reply.call_args[0][0].to_plain_text())
        for cmd in ['backu', 'showu', 'delu']:
            self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, f'!!ms {cmd} ')},
                             {'undo-r1', 'undo-g1'})
        ms.COUNTDOWN_SECONDS = 0
        _run_tree(tree, src, '!!ms backu undo-g1')
        server.execute.assert_not_called()
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle()
        server.execute.assert_called_once_with('mslive @Alex uback undo-g1')
        _run_tree(tree, src, '!!ms del undo-r1')
        _run_tree(tree, src, '!!ms confirm')
        server.execute.assert_called_with('mslive @Alex udel undo-r1')

    def test_back_confirm_countdown_and_abort(self):
        now_ms = int(time.time() * 1000)
        self._write_catalog('global', [{'name': '1', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10}])
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)

        # 1. Start back -> abort during countdown
        ms.COUNTDOWN_SECONDS = 3
        _run_tree(tree, src, '!!ms back 1')
        self.assertIn('!!ms confirm', src.reply.call_args[0][0].to_plain_text())
        server.execute.assert_not_called()

        _run_tree(tree, src, '!!ms confirm')
        time.sleep(0.15)
        _run_tree(tree, src, '!!ms abort')
        time.sleep(0.15)
        server.execute.assert_not_called()

        # 2. Start back -> confirm -> let countdown complete
        ms.COUNTDOWN_SECONDS = 1
        _run_tree(tree, src, '!!ms back 1')
        _run_tree(tree, src, '!!ms confirm')
        time.sleep(1.3)
        server.execute.assert_called_with('mslive @Alex gback 1')

    def test_back_disambiguation_when_same_name_in_both(self):
        now_ms = int(time.time() * 1000)
        self._write_catalog('global', [{'name': '1', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10}])
        self._write_catalog('region', [{'name': '1', 'created_at': now_ms, 'size_bytes': 2048, 'tick': 20,
                                        'dimension': 'minecraft:overworld', 'lo': [0, 0, 0], 'hi': [1, 1, 1]}])
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)

        _run_tree(tree, src, '!!ms back 1')
        msg = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('回档全局备份 1', msg)
        self.assertIn('回档区域备份 1', msg)

        # Explicit delete region with confirm
        _run_tree(tree, src, '!!ms delj 1')
        _run_tree(tree, src, '!!ms confirm')
        server.execute.assert_called_with('mslive @Alex rdel 1')

    def test_permissions_and_command_suggest(self):
        now_ms = int(time.time() * 1000)
        self._write_catalog('global', [{'name': 'g_snap', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10}])
        self._write_catalog('region', [{'name': 'r_snap', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10}])
        self._write_catalog('all', [{'name': 'a_snap', 'created_at': now_ms, 'size_bytes': 2048, 'logical_size_bytes': 8192, 'tick': 10}])
        tree = build_command_tree()

        # 1. Regular non-OP player (GUEST / USER / HELPER): allowed wand, jmake, pmake, help; denied rollback & other admin commands
        for perm in (PermissionLevel.GUEST, PermissionLevel.USER, PermissionLevel.HELPER):
            basic_src, basic_server = _make_source(is_player=True, player='Bob', perm=perm)
            _run_tree(tree, basic_src, '!!ms help')
            _run_tree(tree, basic_src, '!!ms wand on')
            _run_tree(tree, basic_src, '!!ms jmake r1')
            _run_tree(tree, basic_src, '!!ms pmake 0 0 15 15 in 0 r2')
            self.assertEqual(basic_server.execute.call_count, 3)

            basic_sugs = {s.suggest_input for s in tree._entry_generate_suggestions(basic_src, '!!ms ')}
            self.assertEqual(basic_sugs, {'help', 'wand', 'jmake', 'pmake'})

            for denied in (
                '!!ms back g_snap',
                '!!ms backg g_snap',
                '!!ms backj r_snap',
                '!!ms backa a_snap',
                '!!ms make g2',
                '!!ms amake a2',
                '!!ms list',
                '!!ms listj',
                '!!ms lista',
                '!!ms del g_snap',
                '!!ms confirm',
                '!!ms abort',
                '!!ms auto status',
                '!!ms overworld inspect r_snap',
            ):
                with self.assertRaises(RequirementNotMet, msg=f'perm={perm} should be denied: {denied}'):
                    _run_tree(tree, basic_src, denied)

        # 2. OP level 1 in ops.json is still insufficient (requires OP >= 2)
        self._write_ops([{'uuid': '0000', 'name': 'OpOne', 'level': 1}])
        op1_src, _ = _make_source(is_player=True, player='OpOne', perm=PermissionLevel.USER)
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, op1_src, '!!ms back g_snap')
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, op1_src, '!!ms list')

        # 3. OP level 2 in ops.json grants full admin access even if MCDR level is GUEST
        self._write_ops([
            {'uuid': '0000', 'name': 'OpOne', 'level': 1},
            {'uuid': '0001', 'name': 'OpTwo', 'level': 2},
        ])
        op2_src, op2_server = _make_source(is_player=True, player='optwo', perm=PermissionLevel.GUEST)
        _run_tree(tree, op2_src, '!!ms list')
        _run_tree(tree, op2_src, '!!ms make g2')
        op2_server.execute.assert_called_with('mslive @optwo make g2')
        op2_sugs = {s.suggest_input for s in tree._entry_generate_suggestions(op2_src, '!!ms ')}
        self.assertIn('back', op2_sugs)
        self.assertIn('backa', op2_sugs)
        self.assertIn('amake', op2_sugs)

        # Revoking OP in ops.json immediately revokes admin access (cache auto-invalidates)
        self._write_ops([{'uuid': '0000', 'name': 'OpOne', 'level': 1}])
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, op2_src, '!!ms back g_snap')

        # 4. MCDR ADMIN without OP has full access & complete CommandSuggest
        src, _ = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)
        root_sugs = {s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms ')}
        for expected in (
            'list', 'listj', 'lista', 'listu', 'back', 'backg', 'backj', 'backa', 'backu',
            'del', 'delg', 'delj', 'dela', 'delu', 'showg', 'showj', 'showa', 'showu',
            'confirm', 'abort', 'pmake', 'make', 'amake', 'jmake', 'wand', 'help', 'auto',
        ):
            self.assertIn(expected, root_sugs)

        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms back ')}, {'g_snap', 'r_snap', 'a_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms backg ')}, {'g_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms backj ')}, {'r_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms backa ')}, {'a_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms dela ')}, {'a_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms showa ')}, {'a_snap'})
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms pmake 0 0 15 15 in ')}, {'0', '-1', '1'})

    def test_custom_permission_config_overrides(self):
        tree = build_command_tree()
        self._write_ops([{'uuid': '0002', 'name': 'OpTwo', 'level': 2}])
        self._write_catalog('region', [{'name': 'r1', 'created_at': 1000, 'size_bytes': 128, 'tick': 1,
                                        'dimension': 'minecraft:overworld', 'lo': [0, 0, 0], 'hi': [1, 1, 1]}])

        user_src, _ = _make_source(is_player=True, player='Bob', perm=PermissionLevel.USER)
        op2_src, _ = _make_source(is_player=True, player='OpTwo', perm=PermissionLevel.USER)

        # Custom config: allow listj for basic players, raise mc_op_level to 3, accept string MCDR level name
        ms.set_permission_config({
            'basic_mcdr_level': 'user',
            'admin_mcdr_level': 'admin',
            'allow_mc_op': True,
            'mc_op_level': 3,
            'basic_commands': ['help', 'wand', 'jmake', 'pmake', 'listj'],
        })
        _run_tree(tree, user_src, '!!ms listj')
        self.assertIn('r1', user_src.reply.call_args[0][0].to_plain_text())
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, op2_src, '!!ms backj r1')

        # Loading config via on_load applies returned dict
        server = Mock()
        server.get_mcdr_config.return_value = {'working_directory': str(self.server_dir)}
        server.load_config_simple.return_value = {
            'permissions': {
                'allow_mc_op': False,
                'mc_op_level': 2,
                'basic_mcdr_level': 0,
                'admin_mcdr_level': 3,
                'basic_commands': ['help', 'wand', 'jmake', 'pmake'],
            }
        }
        on_load(server, None)
        server.load_config_simple.assert_called_once_with('config.json', failure_policy='raise')
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, op2_src, '!!ms list')

    def test_permission_overrides_help_and_suggestions(self):
        ms.set_permission_config({
            'basic_mcdr_level': 'user',
            'basic_commands': ['help', 'listj', 'wand', 'make'],
            'admin_commands': ['make'],
        })
        tree = build_command_tree()
        user, server = _make_source(is_player=True, player='Bob', perm=PermissionLevel.USER)
        guest, _ = _make_source(is_player=True, player='Guest', perm=PermissionLevel.GUEST)
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, guest, '!!ms wand on')
        _run_tree(tree, user, '!!ms help')
        help_text = user.reply.call_args[0][0].to_plain_text()
        self.assertIn('!!ms listj', help_text)
        self.assertNotIn('!!ms jmake', help_text)
        self.assertNotIn('!!ms make', help_text)
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(user, '!!ms ')},
                         {'help', 'listj', 'wand'})
        for cmd in ['make name', 'auto jmake off', 'deljp 1-3', 'delap 1-3', 'delp 1-3',
                    'backu name', 'the_end restore name CONFIRM']:
            with self.assertRaises(RequirementNotMet, msg=cmd):
                _run_tree(tree, user, '!!ms ' + cmd)
        self.assertFalse(list(tree._entry_generate_suggestions(user, '!!ms backj ')))
        server.execute.assert_not_called()

    def test_bad_permission_config_does_not_grant_access_or_overwrite_file(self):
        server = Mock()
        server.get_mcdr_config.return_value = {'working_directory': str(self.server_dir)}
        self._write_ops([{'name': 'Alice', 'level': 4}])
        player, _ = _make_source(is_player=True, player='Alice', perm=PermissionLevel.ADMIN)
        console, _ = _make_source(is_console=True, perm=PermissionLevel.GUEST)
        for bad in [None, {'permissions': {'admin_mcdr_level': -1}},
                    {'permissions': {'allow_mc_op': 'false'}}, {'permissions': {'mc_op_level': 0}}]:
            with self.subTest(bad=bad):
                server.load_config_simple.return_value = bad
                on_load(server, None)
                tree = server.register_command.call_args[0][0]
                for cmd in ('!!ms list', '!!ms wand on'):
                    with self.assertRaises(RequirementNotMet):
                        _run_tree(tree, player, cmd)
                _run_tree(tree, console, '!!ms help')
                _run_tree(tree, console, '!!ms list')
                server.save_config_simple.assert_not_called()

    def test_pending_restore_and_delete_are_bound_to_requester(self):
        self._write_catalog('global', [{'name': 'one', 'created_at': 1}, {'name': 'two', 'created_at': 2}])
        tree = build_command_tree()
        alice, server = _make_source(is_player=True, player='Alice', perm=PermissionLevel.USER)
        bob, other = _make_source(is_player=True, player='Bob')
        self._write_ops([{'name': 'Alice', 'level': 2}])
        for action in ['backg', 'delg']:
            _run_tree(tree, alice, '!!ms ' + action + ' one')
            _run_tree(tree, bob, '!!ms delg two')
            _run_tree(tree, bob, '!!ms confirm')
            self.assertEqual(ms._pending_op['owner'], 'Alice')
            self.assertEqual(ms._pending_op['name'], 'one')
            other.execute.assert_not_called()
            _run_tree(tree, alice, '!!ms abort')
        _run_tree(tree, alice, '!!ms delg one')
        self._write_ops([])
        with self.assertRaises(RequirementNotMet):
            _run_tree(tree, alice, '!!ms confirm')
        server.execute.assert_not_called()

    def _auto_bridge(self, server, world=None):
        commands = []
        server.is_server_running.return_value = True

        def execute(cmd):
            commands.append(cmd)
            if 'mslive job ' in cmd:
                token = cmd.split('mslive job ')[1].split()[0]
                result = ('selection minecraft:the_nether 4 8 16 32' if ' selection ' in cmd else 'saved')
                ms.on_info(server, Mock(is_user=False, content=f'[MachineState] JOB_OK {token} {result}'))
            if cmd.startswith('mslive aflush '):
                tok = cmd.split()[2]
                ms.on_info(server, Mock(is_user=False, content=f'[MachineState] AFLUSH_OK token={tok} tick=500 world={world}'))

        server.execute.side_effect = execute
        return commands

    def test_notify_defaults_toggle_persistence_and_silence(self):
        src, server = _make_source(is_player=True, player='Alex')
        tree = build_command_tree()
        _run_tree(tree, src, '!!ms auto notify')
        self.assertIn('开启', src.reply.call_args[0][0])
        _run_tree(tree, src, '!!ms auto make 1h')
        before = ms._jobs_path().read_bytes()
        _run_tree(tree, src, '!!ms auto notify off')
        self.assertEqual(before, ms._jobs_path().read_bytes())
        ms.reset_runtime_state()
        ms._start_jobs(server)
        ms._worker_stop.set()
        ms._worker_wake.set()
        self.assertFalse(ms._notify_enabled)
        _run_tree(tree, src, '!!ms auto status')
        self.assertIn('全服广播：关闭', src.reply.call_args[0][0])
        commands = self._auto_bridge(server)
        ms._jobs['make']['due'] = time.time() - 1
        ms._auto_cycle(server, threading.Event())
        self.assertEqual(len(commands), 1)
        ms._notify_success(server, 'delg', {'period': '3d'}, 12, 0.5)
        server.broadcast.assert_not_called()
        _run_tree(tree, src, '!!ms auto notify on')
        self.assertTrue(json.loads(ms._notify_path().read_text())['enabled'])
        self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms auto notify ')},
                         {'on', 'off'})

    def test_warn_start_success_failure_and_chat_failure(self):
        src, server = _make_source(is_console=True)
        server.is_server_running.return_value = True
        stop = threading.Event()
        self._write_catalog('auto/global', [{'name': 'record', 'size_bytes': 2 * 1024 * 1024}])
        ms._update_jobs({'make': dict(period='1h', due=110, interval=3600)})
        with patch.object(ms.time, 'time', return_value=99) as clock, patch.object(ms, '_run_job', return_value='record') as run:
            ms._auto_cycle(server, stop)
            server.broadcast.assert_not_called()
            self.assertEqual(ms._auto_wait(), 1)
            clock.return_value = 100
            ms._auto_cycle(server, stop)
            ms._auto_cycle(server, stop)
            self.assertEqual(server.broadcast.call_count, 1)
            self.assertIn('10 秒后执行自动全局备份', server.broadcast.call_args[0][0].to_plain_text())
            clock.return_value = 109
            ms._auto_cycle(server, stop)
            run.assert_not_called()
            clock.return_value = 110
            ms._auto_cycle(server, stop)
            run.assert_called_once()
            chat = [c[0][0].to_plain_text() for c in server.broadcast.call_args_list]
            self.assertIn('正在执行', chat[1])
            self.assertIn('新增 2.00MB', chat[2])
            self.assertIn('耗时', chat[2])
            clock.return_value = 3700
            ms._auto_cycle(server, stop)
            run.side_effect = RuntimeError('/private/server/path')
            clock.return_value = 3710
            ms._auto_cycle(server, stop)
            failed = server.broadcast.call_args[0][0].to_plain_text()
            self.assertIn('失败', failed)
            self.assertNotIn('/private', failed)
            self.assertEqual(ms._jobs['make']['due'], 4010)
            server.broadcast.side_effect = RuntimeError('chat unavailable')
            run.side_effect = None
            clock.return_value = 4000
            ms._auto_cycle(server, stop)
            clock.return_value = 4010
            ms._auto_cycle(server, stop)
            self.assertEqual(ms._jobs['make']['error'], '')
            self.assertEqual(run.call_count, 3)

    def test_auto_del_time_suggestions_hours_and_invalid_names(self):
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex')
        commands = self._auto_bridge(server)
        now = int(time.time() * 1000)
        for kind in ms.KINDS.values():
            self._write_catalog('auto/' + kind, [{'name': 'old', 'created_at': now - 13 * 3600000},
                                                 {'name': 'new', 'created_at': now - 11 * 3600000}])
        for cmd in ['del', 'delg', 'delj', 'dela']:
            prefix = '!!ms auto ' + cmd
            suggestions = {s.suggest_input for s in tree._entry_generate_suggestions(src, prefix + ' ')}
            self.assertTrue({'12h', '3d', 'off'} <= suggestions)
            self.assertFalse({'old', 'new'} & suggestions)
            _run_tree(tree, src, prefix)
            self.assertIn('保留时长', src.reply.call_args[0][0])
            for bad in ['old', '30m', '0h']:
                _run_tree(tree, src, prefix + ' ' + bad)
                self.assertIsNone(ms._pending_op)
        _run_tree(tree, src, '!!ms auto delj 12h')
        self.assertIn('12 小时', src.reply.call_args[0][0].to_plain_text())
        _run_tree(tree, src, '!!ms confirm')
        ms._auto_cycle(server, threading.Event())
        self.assertEqual(len(commands), 1)
        self.assertIn(' auto rdelmany old:', commands[0])
        self.assertNotIn('new:', commands[0])
        self.assertIn('12 小时前的 1 个区域备份', server.broadcast.call_args[0][0].to_plain_text())
        ms._notify_success(server, 'delj', {'period': '3d'}, 0, 0.1)
        server.broadcast.assert_called_once()

    def test_jmake_off_stops_only_areas_including_announced_and_pending(self):
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex')
        server.is_server_running.return_value = True
        self.assertIn('off', {s.suggest_input for s in tree._entry_generate_suggestions(src, '!!ms auto jmake ')})
        self._write_catalog('auto/region', [{'name': 'kept', 'created_at': 123}])
        for cmd in ['make 1h', 'amake 2h', 'delj 3d']:
            _run_tree(tree, src, '!!ms auto ' + cmd)
        _run_tree(tree, src, '!!ms confirm')
        ms._jobs['delj']['due'] = time.time() + 3600
        for name in ['a', 'b', 'c']:
            _run_tree(tree, src, f'!!ms auto jmake 10 20 30 40 in 0 {name} 5h')
        _run_tree(tree, src, '!!ms auto jmake c off')
        self.assertNotIn('jmake:c', ms._jobs)
        ms._jobs['jmake:b']['due'] = time.time() + 5
        ms._auto_cycle(server, threading.Event())
        self.assertIn('jmake:b', ms._notice_until)
        token = object()
        ms._wand_requests['pending'] = token
        _run_tree(tree, src, '!!ms auto jmake off')
        with patch.object(ms, '_job_call', return_value='selection minecraft:overworld 0 0 5 5'):
            ms._wand_timer(src, 'pending', '1h', token)
        self.assertFalse(ms._notice_until)
        self.assertEqual(set(ms._jobs), {'make', 'amake', 'delj'})
        self.assertEqual(set(json.loads(ms._jobs_path().read_text())), set(ms._jobs))
        self.assertTrue(ms.find_item('auto/region', 'kept'))
        server.execute.assert_not_called()

    def test_manual_and_scheduled_coordinates_cover_the_same_region(self):
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex')
        _run_tree(tree, src, '!!ms pmake 20 10 40 30 in 0 drill_02')
        server.execute.assert_called_once_with(
            'execute in minecraft:overworld run mslive @Alex pmake drill_02 20 10 40 30'
        )
        _run_tree(tree, src, '!!ms auto jmake 10 20 30 40 in 0 b_1 5h')
        job = ms._jobs['jmake:b_1']
        self.assertEqual(job['coords'], [20, 10, 40, 30])
        self.assertEqual(job['dim'], 'overworld')
        self.assertEqual(job['interval'], 5 * 3600)

    def test_auto_schedules_and_wand(self):
        import threading
        src, server = _make_source(is_player=True, player='Alex')
        commands = self._auto_bridge(server, self._create_sample_world())
        tree = build_command_tree()
        for cmd in ['make 1h', 'amake 2h', 'jmake -2 5 12 16 in 0 b_1 5h', 'jmake bot 30m']:
            _run_tree(tree, src, '!!ms auto ' + cmd)
        for _ in range(100):
            if 'jmake:bot' in ms._jobs:
                break
            time.sleep(0.01)
        self.assertEqual(ms._jobs['jmake:b_1']['coords'], [5, -2, 16, 12])
        self.assertEqual(ms._jobs['jmake:bot']['dim'], 'the_nether')
        self.assertEqual(ms._jobs['jmake:bot']['coords'], [4, 8, 16, 32])
        self.assertEqual({k: j['interval'] for k, j in ms._jobs.items()},
                         {'make': 3600, 'amake': 7200, 'jmake:b_1': 18000, 'jmake:bot': 1800})
        ms.reset_runtime_state()
        ms._start_jobs(server)
        ms._worker_stop.set()
        ms._worker_wake.set()
        self.assertIn('jmake:bot', ms._jobs)
        ms._auto_cycle(server, threading.Event())
        self.assertEqual(len(commands), 1)
        for job in ms._jobs.values():
            job['due'] = time.time() + 10
        ms._auto_cycle(server, threading.Event())
        with patch.object(ms.time, 'time', return_value=time.time() + 11):
            ms._auto_cycle(server, threading.Event())
        messages = [c[0][0].to_plain_text() for c in server.broadcast.call_args_list]
        self.assertTrue(any('自动完全备份完成' in msg and '新增' in msg for msg in messages))
        self.assertTrue(any('自动区域备份「b_1」完成' in msg for msg in messages))
        self.assertTrue(all(not j.get('error') for j in ms._jobs.values()), ms._jobs)
        self.assertTrue(any(' auto make make-' in cmd for cmd in commands))
        self.assertTrue(any(' auto pmake b_1-' in cmd and cmd.endswith(' 5 -2 16 12') for cmd in commands))
        self.assertTrue(any('execute in minecraft:the_nether' in cmd and cmd.endswith(' 4 8 16 32') for cmd in commands))
        self.assertTrue(any(cmd.startswith('mslive aresume ') for cmd in commands))
        self.assertEqual(len(ms.load_catalog('auto/all')), 1)
        self.assertEqual(ms.load_catalog('all'), [])
        self.assertTrue(all(j['due'] > time.time() for j in ms._jobs.values()))
        for cmd in ['make off', 'amake off', 'jmake b_1 off', 'jmake bot off']:
            _run_tree(tree, src, '!!ms auto ' + cmd)
        self.assertFalse(ms._jobs)
        self.assertEqual(json.loads(ms._jobs_path().read_text()), {})

    @patch.object(ms, 'AUTO_NOTICE_SECONDS', 0)
    def test_background_scheduler_delivers_once_and_surfaces_failure(self):
        import threading
        src, server = _make_source(is_console=True, perm=PermissionLevel.OWNER)
        server.is_server_running.return_value = True
        done = threading.Event()

        def execute(cmd):
            token = cmd.split()[2]
            ms.on_info(server, Mock(is_user=False, content=f'[MachineState] JOB_FAIL {token} MachineState busy'))
            done.set()

        server.execute.side_effect = execute
        ms._update_jobs({'make': dict(period='1h', due=time.time() - 12000, interval=3600)})
        ms._start_jobs(server)
        self.assertTrue(done.wait(2))
        for _ in range(100):
            if ms._jobs['make'].get('error'):
                break
            time.sleep(0.01)
        self.assertEqual(ms._jobs['make']['error'], 'MachineState busy')
        self.assertGreater(ms._jobs['make']['due'], time.time())
        _run_tree(build_command_tree(), src, '!!ms auto make off')
        self.assertNotIn('make', ms._jobs)
        server.execute.assert_called_once()

    def test_auto_retention_isolated_and_persistent(self):
        import threading
        src, server = _make_source(is_player=True, player='Alex')
        commands = self._auto_bridge(server)
        tree = build_command_tree()
        world = self._create_sample_world()
        ms.create_all_backup('shared', world)
        ms.create_all_backup('shared', world, kind='auto/all')
        ms.create_all_backup('keep', world, kind='auto/all')
        path = ms._all_manifests_dir('auto/all') / 'shared.json.gz'
        old = ms._read_all_manifest_file(path)
        old['created_at'] = 100
        ms._write_json_atomic(path, old, compressed=True)
        ms._rebuild_all_catalog('auto/all')
        for kind in ['global', 'region', 'undo/region']:
            self._write_catalog(kind, [{'name': 'shared', 'created_at': 100}])
        for kind in ['auto/global', 'auto/region']:
            self._write_catalog(kind, [{'name': 'shared', 'created_at': 100},
                                       {'name': 'recent', 'created_at': int(time.time() * 1000)}])
        _run_tree(tree, src, '!!ms auto del 3d')
        self.assertFalse(ms._jobs)
        _run_tree(tree, src, '!!ms confirm')
        ms._auto_cycle(server, threading.Event())
        self.assertEqual(len(commands), 2)
        self.assertTrue(any(c.endswith(' auto gdelmany shared:100') for c in commands))
        self.assertTrue(any(c.endswith(' auto rdelmany shared:100') for c in commands))
        self.assertIsNone(ms.find_item('auto/all', 'shared'))
        ms.validate_all_backup('keep', 'auto/all')
        ms.validate_all_backup('shared')
        self.assertEqual(len(ms.load_catalog('undo')), 1)
        self.assertTrue(all(j['due'] > time.time() for j in ms._jobs.values()))
        _run_tree(tree, src, '!!ms auto delj off')
        self.assertEqual(set(ms._jobs), {'delg', 'dela'})
        _run_tree(tree, src, '!!ms auto del off')
        self.assertFalse(ms._jobs)

    def test_auto_separate_lists_and_actions(self):
        src, server = _make_source(is_player=True, player='Alex')
        tree = build_command_tree()
        for suffix, kind in ms.KINDS.items():
            self._write_catalog('auto/' + kind, [{'name': 'timer_' + suffix, 'created_at': 12345}])
            self._write_catalog(kind, [{'name': 'manual', 'created_at': 12345}])
            cmd = 'list' + ('' if suffix == 'g' else suffix)
            _run_tree(tree, src, '!!ms auto ' + cmd)
            message = src.reply.call_args[0][0].to_plain_text()
            self.assertIn('timer_' + suffix, message)
            self.assertNotIn('manual', message)
            _run_tree(tree, src, '!!ms ' + cmd)
            self.assertNotIn('timer_', src.reply.call_args[0][0].to_plain_text())
            self.assertEqual({s.suggest_input for s in tree._entry_generate_suggestions(src, f'!!ms auto back{suffix} ')}, {'timer_' + suffix})
            _run_tree(tree, src, f'!!ms auto show{suffix} timer_{suffix}')
            self.assertIn('自动', src.reply.call_args[0][0].to_plain_text())
        ms.COUNTDOWN_SECONDS = 0
        _run_tree(tree, src, '!!ms auto backj timer_j')
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle()
        server.execute.assert_called_with('mslive @Alex auto rback timer_j')
        _run_tree(tree, src, '!!ms auto removeg timer_g')
        _run_tree(tree, src, '!!ms confirm')
        server.execute.assert_called_with('mslive @Alex auto gdel timer_g')

    def test_delp_all_manual_slots_and_freeze_targets(self):
        src, server = _make_source(is_player=True, player='Alex')
        commands = self._auto_bridge(server)
        world = self._create_sample_world()
        ms.create_all_backup('foo', world)
        ms.create_all_backup('foo', world, kind='auto/all')
        rows = [{'name': 'slot_' + str(i), 'created_at': 1000 - i} for i in range(1, 17)]
        for kind in ['global', 'region', 'auto/global', 'undo/region']:
            self._write_catalog(kind, rows)
        tree = build_command_tree()
        _run_tree(tree, src, '!!ms delp 1-15')
        self.assertEqual(set(ms._pending_op['selected']), {'region', 'global', 'all'})
        self.assertNotIn('slot_16', ms._pending_op['selected']['global'])
        self.assertFalse(commands)
        self._write_catalog('global', [{'name': 'new', 'created_at': 1001}] + rows)
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle()
        self.assertEqual(len(commands), 2)
        self.assertTrue(any(' gdelmany ' in cmd for cmd in commands))
        self.assertTrue(any(' rdelmany ' in cmd for cmd in commands))
        self.assertTrue(all('slot_15:985' in cmd and 'slot_16:' not in cmd and 'new:' not in cmd and ' auto ' not in cmd for cmd in commands))
        self.assertEqual(ms.load_catalog('all'), [])
        ms.validate_all_backup('foo', 'auto/all')

    def test_range_typed_stale_and_abort(self):
        src, server = _make_source(is_player=True, player='Alex')
        commands = self._auto_bridge(server)
        tree = build_command_tree()
        for cmd, kind in [('delj', 'region'), ('dela', 'all'), ('delgp', 'global')]:
            self._write_catalog(kind, [{'name': '2-2', 'created_at': 3}, {'name': 'selected', 'created_at': 2}])
            _run_tree(tree, src, f'!!ms {cmd} 2-2')
            self.assertEqual(ms._pending_op['selected'], {kind: {'selected': 2}})
            _run_tree(tree, src, '!!ms abort')
        _run_tree(tree, src, '!!ms delj 1-2')
        self._write_catalog('region', [{'name': 'selected', 'created_at': 3000}])
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle()
        self.assertFalse(commands)
        for cmd in ['delgp 0-10', 'delp 5-1', 'auto make 0h', 'auto amake -1h', 'auto del 0d']:
            _run_tree(tree, src, '!!ms ' + cmd)
        self.assertIsNone(ms._pending_op)
        self.assertFalse(ms._jobs)

    def test_amake_incremental_dedup_lista_showa_and_dela_gc(self):
        world = self._create_sample_world('world2')
        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)
        server.is_server_running.return_value = True

        executed = []

        def fake_execute(cmd):
            executed.append(cmd)
            if cmd.startswith('mslive aflush '):
                tok = cmd.split()[2]
                info = Mock(is_user=False, content=f'[MachineState] AFLUSH_OK token={tok} tick=500 world={world}')
                ms.on_info(server, info)

        server.execute.side_effect = fake_execute

        # 1. First full backup (7 files, session.lock excluded)
        _run_tree(tree, src, '!!ms amake 1')
        self._wait_all_idle()
        self.assertTrue(any(c.startswith('mslive aflush ') for c in executed))
        self.assertTrue(any(c.startswith('mslive aresume ') for c in executed))

        item1 = ms.find_item('all', '1')
        self.assertIsNotNone(item1)
        self.assertEqual(item1['world_name'], 'world2')
        self.assertEqual(item1['tick'], 500)
        self.assertEqual(item1['total_files'], 7)
        self.assertEqual(item1['new_blobs'], 7)
        self.assertEqual(item1['reused_blobs'], 0)

        # 2. Modify only 1 playerdata file and add 1 new playerdata file -> incremental dedup
        (world / 'playerdata' / 'uuid-alex.dat').write_bytes(b'ALEX-INVENTORY-V2-UPDATED')
        (world / 'playerdata' / 'uuid-steve.dat').write_bytes(b'STEVE-INVENTORY-V1')
        _run_tree(tree, src, '!!ms amake 2')
        self._wait_all_idle()

        item2 = ms.find_item('all', '2')
        self.assertIsNotNone(item2)
        self.assertEqual(item2['total_files'], 8)
        self.assertEqual(item2['changed_files'], 2)
        self.assertEqual(item2['new_blobs'], 2)
        self.assertEqual(item2['reused_blobs'], 6)

        # 3. Verify lista & showa UI
        _run_tree(tree, src, '!!ms lista')
        lista_plain = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('【完全备份】', lista_plain)
        self.assertIn('注释: 1', lista_plain)
        self.assertIn('注释: 2', lista_plain)

        _run_tree(tree, src, '!!ms showa 2')
        showa_plain = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('完全备份详情: 2', showa_plain)
        self.assertIn('world2', showa_plain)

        # 4. Delete backup 2 -> GC frees only the 2 blobs unique to backup 2; backup 1 stays valid
        blobs_before = list((self.root / 'all' / 'blobs').rglob('*.zlib'))
        self.assertEqual(len(blobs_before), 9)

        _run_tree(tree, src, '!!ms dela 2')
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle()

        self.assertIsNone(ms.find_item('all', '2'))
        self.assertIsNotNone(ms.find_item('all', '1'))
        blobs_after = list((self.root / 'all' / 'blobs').rglob('*.zlib'))
        self.assertEqual(len(blobs_after), 7)
        ms.validate_all_backup('1')

    def test_amake_vanilla_flush_fallback(self):
        self._create_sample_world('world2')
        tree = build_command_tree()
        src, server = _make_source(is_console=True, perm=PermissionLevel.OWNER)
        server.is_server_running.return_value = True

        executed = []

        def fake_execute(cmd):
            executed.append(cmd)
            if cmd.startswith('mslive aflush '):
                # Simulate older mod jar that does not recognize aflush
                ms.on_info(server, Mock(is_user=False, content='[MachineState] mslive pmake <id> ...'))
            elif cmd == 'save-all flush':
                ms.on_info(server, Mock(is_user=False, content='Saved the game'))

        server.execute.side_effect = fake_execute

        _run_tree(tree, src, '!!ms amake legacy_ok')
        self._wait_all_idle()

        self.assertIn('save-off', executed)
        self.assertIn('save-all flush', executed)
        self.assertIn('save-on', executed)
        self.assertIsNotNone(ms.find_item('all', 'legacy_ok'))

    def test_backa_restarts_server_and_restores_all_data_and_playerdata(self):
        world = self._create_sample_world('world2')
        ms.create_all_backup('1', world, tick=1000)

        # Mutate world & playerdata heavily after backup 1
        (world / 'playerdata' / 'uuid-alex.dat').write_bytes(b'CORRUPTED-LATER-INVENTORY')
        (world / 'playerdata' / 'stray-player.dat').write_bytes(b'STRAY')
        (world / 'DIM-1' / 'region' / 'r.0.0.mca').unlink()
        (world / 'datapacks').rmdir()

        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)
        server.is_server_running.return_value = True

        lifecycle = []

        def fake_stop():
            lifecycle.append('stop')
            server.is_server_running.return_value = False
            return True

        def fake_wait():
            lifecycle.append('wait_until_stop')

        def fake_start():
            # At start time, world must already be restored!
            self.assertEqual((world / 'playerdata' / 'uuid-alex.dat').read_bytes(), b'ALEX-INVENTORY-V1')
            lifecycle.append('start')
            server.is_server_running.return_value = True
            return True

        server.stop.side_effect = fake_stop
        server.wait_until_stop.side_effect = fake_wait
        server.start.side_effect = fake_start

        ms.COUNTDOWN_SECONDS = 1
        _run_tree(tree, src, '!!ms backa 1')
        prompt = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('重启服务器', prompt)

        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle(timeout=5.0)

        self.assertEqual(lifecycle, ['stop', 'wait_until_stop', 'start'])
        self.assertEqual((world / 'playerdata' / 'uuid-alex.dat').read_bytes(), b'ALEX-INVENTORY-V1')
        self.assertEqual((world / 'DIM-1' / 'region' / 'r.0.0.mca').read_bytes(), b'NETHER-REGION-0-0' * 50)
        self.assertEqual((world / 'region' / 'r.0.0.mca').read_bytes(), b'OVERWORLD-REGION-0-0' * 100)
        self.assertFalse((world / 'playerdata' / 'stray-player.dat').exists())
        self.assertTrue((world / 'datapacks').is_dir())
        self.assertFalse((world / 'session.lock').exists())

    def test_backa_preflight_refuses_stop_when_blob_missing(self):
        world = self._create_sample_world('world2')
        ms.create_all_backup('broken', world, tick=200)
        # Delete one blob to simulate storage corruption
        any_blob = next((self.root / 'all' / 'blobs').rglob('*.zlib'))
        any_blob.unlink()

        tree = build_command_tree()
        src, server = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)
        server.is_server_running.return_value = True

        ms.COUNTDOWN_SECONDS = 1
        _run_tree(tree, src, '!!ms backa broken')
        _run_tree(tree, src, '!!ms confirm')
        self._wait_all_idle(timeout=5.0)

        server.stop.assert_not_called()
        server.start.assert_not_called()

    def test_back_three_way_disambiguation(self):
        now_ms = int(time.time() * 1000)
        self._write_catalog('global', [{'name': 'same', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10}])
        self._write_catalog('region', [{'name': 'same', 'created_at': now_ms, 'size_bytes': 1024, 'tick': 10,
                                        'dimension': 'minecraft:overworld', 'lo': [0, 0, 0], 'hi': [1, 1, 1]}])
        self._write_catalog('all', [{'name': 'same', 'created_at': now_ms, 'size_bytes': 1024, 'logical_size_bytes': 4096, 'tick': 10}])
        tree = build_command_tree()
        src, _ = _make_source(is_player=True, player='Alex', perm=PermissionLevel.ADMIN)

        _run_tree(tree, src, '!!ms back same')
        msg = src.reply.call_args[0][0].to_plain_text()
        self.assertIn('回档全局备份 same', msg)
        self.assertIn('回档区域备份 same', msg)
        self.assertIn('回档完全备份 same', msg)


if __name__ == '__main__':
    unittest.main()
