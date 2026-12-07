"""Narrow package/link/direct-verifier lease wrappers; not full native/APK acceptance."""
import importlib.util
import os
from pathlib import Path
import sys
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'scripts'))
import native_build_lease as L


def load(name, filename):
    spec=importlib.util.spec_from_file_location(name,ROOT/'scripts'/filename)
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    return module


def suite(out):
    out.mkdir(parents=True)
    build=out/'build';build.mkdir()
    native=load('lease_native_verify','verify-native-artifact.py')
    package=load('lease_package_verify','verify-gradle-apk.py')
    link=load('lease_link','link-native-artifact.py')
    events=[]
    with L.lease(build) as fd:
        def native_body(root,prepared,borrowed):
            if borrowed!=fd:raise AssertionError('nested verifier opened a recursive generation lease')
            L.require(root,borrowed);events.append('native-read-replay-receipt')
            return {'generation':'same'}
        def package_body(apks,report,root,borrowed):
            L.require(root,borrowed)
            with patch.object(native,'_verify_locked',native_body):
                result=native.verify(root,out/'prepared',borrowed)
            L.require(root,borrowed);events.append('APK-native-copy-and-report')
            return result
        with patch.dict(os.environ,{L.ENV:str(fd)}),patch.object(package,'_verify_locked',package_body):
            if package.verify(out/'apk',out/'report',build)!={'generation':'same'}:
                raise AssertionError('package lease wrapper result')
        # An invalid inherited FD cannot fall back to an acquired lease, even if
        # the lock path exists and no actual native input has been accessed yet.
        fake=os.open(build/'.artifact-build.lock',os.O_RDWR)
        try:
            try:native.verify(build,out/'prepared',fake)
            except ValueError as error:
                if 'actual original exclusive' not in str(error):raise
            else:raise AssertionError('direct verify accepted fake descriptor')
        finally:os.close(fake)
        from types import SimpleNamespace
        args=SimpleNamespace(objects=build/'qwen-objects.txt')
        with patch.dict(os.environ,{L.ENV:str(fd)}),patch.object(link,'_link_locked',
                lambda value,root,borrowed: (L.require(root,borrowed),events.append('link-same-lease'))):
            link.link(args)
        L.require(build,fd) # nested returns must never unlock the borrowed OFD
    if events!=['native-read-replay-receipt','APK-native-copy-and-report','link-same-lease']:
        raise AssertionError('generation boundary sequence differs')
    (out/'result.txt').write_text('\n'.join(events)+'\n')
    print('PASS actual package/link/direct-verifier lease wrappers borrow same inode/FD and reject fake authority (body seams, no APK)')
