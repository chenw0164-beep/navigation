import json
from pathlib import Path
import subprocess
import tempfile

root=Path(__file__).resolve().parents[1]
java=Path("C:/JDK17/bin/java.exe")
with tempfile.TemporaryDirectory(prefix="loopback-tests-",dir=root/"build") as tmp:
    subprocess.run([str(java.with_name("javac.exe")),"--release","8","-Xlint:all","-Werror","-encoding","UTF-8",
                    "-d",tmp,str(root/"src/com/navhud/trafficpilot/LoopbackExport.java"),
                    str(root/"tests/host/android/os/SystemClock.java"),str(root/"tests/TestPilotLoopback.java")],check=True)
    result=subprocess.run([str(java),"-ea","-cp",tmp,"TestPilotLoopback"],capture_output=True,text=True,check=True,timeout=10)
    print(json.dumps({"passed":True,"actual_tcp_loopback":True,"assertions":int(result.stdout.strip()),
                      "device_container":False}))

