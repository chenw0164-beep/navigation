"""Host observation/notification tests plus safety checks; no Android device operations."""
from pathlib import Path
import json
import subprocess
import tempfile

ROOT=Path(__file__).resolve().parents[1]
JAVA=Path('C:/JDK17/bin/java.exe')

def main():
    out=Path(tempfile.mkdtemp(prefix='background-tests-',dir=ROOT/'build'))
    source=ROOT/'src/com/navhud/trafficpilot/BackgroundSupport.java'
    sources=[source,source.with_name('LoopbackExport.java'),ROOT/'tests/host/android/os/SystemClock.java']+sorted((ROOT/'tests/background-host').rglob('*.java'))
    subprocess.run([str(JAVA.with_name('javac.exe')),'-encoding','UTF-8','--release','8','-Xlint:all','-Werror','-d',str(out),*map(str,sources)],check=True)
    result=subprocess.run([str(JAVA),'-ea','-cp',str(out),'TestBackground'],capture_output=True,text=True,check=True)
    count=int(result.stdout.strip().split('\t')[1])
    assert count>=23
    activity=(ROOT/'src/com/navhud/trafficpilot/BackgroundSettingsActivity.java').read_text(encoding='utf-8')
    assert 'ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS' in activity
    assert 'ACTION_APPLICATION_DETAILS_SETTINGS' in activity
    assert 'FLAG_KEEP_SCREEN_ON' not in activity and 'Settings.Secure.put' not in activity
    helper=source.read_text(encoding='utf-8')
    assert 'newWakeLock(' not in helper and '.acquire(' not in helper and 'startForegroundService(' not in helper
    report={'passed':True,'host_assertions':count,'source_safety_checks':5,
            'actual_production_source':str(source),'limitations':['Explicit Android mocks for host tests','No Android ART/system dialog/Doze runtime verification']}
    (ROOT/'background-test-report-v4.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps(report,ensure_ascii=False))

if __name__=='__main__':main()
