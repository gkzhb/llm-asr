"""Sandbox helper: no private key or password leaves the private tmpfs/process."""
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile

jdk, jar, source, output = sys.argv[1:]
os.umask(0o077)
with tempfile.TemporaryDirectory(prefix='experiment-key-', dir='/tmp') as tmp:
    ks = str(Path(tmp)/'temporary.p12')
    env = dict(os.environ, MR2_EPHEMERAL_PASS=secrets.token_hex(32))
    common = ['-keystore',ks,'-storetype','PKCS12','-storepass:env','MR2_EPHEMERAL_PASS']
    subprocess.run([jdk+'/bin/keytool','-genkeypair',*common,'-alias','vadexperiment',
                    '-dname','CN=Local Silero VAD Experiment,O=Experiment Only',
                    '-keyalg','RSA','-keysize','2048','-validity','3650','-noprompt'],check=True,env=env)
    subprocess.run([jdk+'/bin/java','-jar',jar,'sign','--ks',ks,'--ks-type','PKCS12',
                    '--ks-key-alias','vadexperiment','--ks-pass','env:MR2_EPHEMERAL_PASS',
                    '--min-sdk-version','29','--v1-signing-enabled','false','--v2-signing-enabled','true',
                    '--v3-signing-enabled','true','--v4-signing-enabled','false','--out',output,source],
                   check=True,env=env)
print('PASS separate ephemeral experiment key used; temp key removed')
