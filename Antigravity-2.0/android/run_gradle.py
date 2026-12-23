import os
import shutil
import subprocess
import sys


def resolve_java_home(current: str | None) -> str | None:
    if current and os.path.isdir(current):
        return current
    java_exe = shutil.which('java')
    if java_exe:
        candidate = os.path.dirname(os.path.dirname(os.path.realpath(java_exe)))
        if os.path.isdir(candidate):
            return candidate
    for base in (r'C:\Program Files\Eclipse Adoptium', r'C:\Program Files\Java'):
        if os.path.isdir(base):
            for entry in sorted(os.listdir(base), reverse=True):
                full = os.path.join(base, entry)
                if os.path.isdir(full):
                    return full
    return current


env = os.environ.copy()
resolved_java = resolve_java_home(env.get('JAVA_HOME'))
if resolved_java:
    env['JAVA_HOME'] = resolved_java
    env['PATH'] = os.path.join(resolved_java, 'bin') + os.pathsep + env.get('PATH', '')

if not env.get('ANDROID_HOME') or not os.path.isdir(env['ANDROID_HOME']):
    env['ANDROID_HOME'] = os.path.expandvars(r'%LOCALAPPDATA%\Android\Sdk')

args = sys.argv[1:] if len(sys.argv) > 1 else [':core:network:testDebugUnitTest', '--tests', '*DesktopHubConnectionTest*', '--console=plain']

cmd = ['cmd.exe', '/c', r'.\gradlew.bat'] + args
print("Executing:", " ".join(cmd), flush=True)

proc = subprocess.Popen(
    cmd,
    env=env,
    stdin=subprocess.DEVNULL,
    stdout=subprocess.PIPE,
    stderr=subprocess.STDOUT,
    text=True,
    bufsize=1
)

for line in iter(proc.stdout.readline, ''):
    print(line, end='', flush=True)

proc.stdout.close()
returncode = proc.wait()
print("\nProcess finished with exit code:", returncode, flush=True)
sys.exit(returncode)
