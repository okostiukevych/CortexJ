"""Test the Java kernel with the Jupyter reference client after the Lab test run."""
from pathlib import Path
from socket import create_server
from subprocess import PIPE, Popen
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

from jupyter_client import BlockingKernelClient


def check_live_output(client):
    # The cell cannot return until the reference client has both streams.
    with create_server(("127.0.0.1", 0)) as server:
        server.settimeout(15)
        port = server.getsockname()[1]
        code = ('{ try (var gate = new java.net.Socket("127.0.0.1", ' + str(port) + ')) {'
                ' System.out.print("before"); System.out.flush();'
                ' System.err.print("warning"); System.err.flush();'
                ' gate.getInputStream().read(); System.out.print("after"); } }')
        request = client.execute(code)
        output = []
        released = False
        with server.accept()[0] as gate:
            while True:
                message = client.get_iopub_msg(timeout=15)
                if message["parent_header"].get("msg_id") != request:
                    continue
                content = message["content"]
                if message["msg_type"] == "stream":
                    name = content["name"]
                    if output and output[-1][0] == name:
                        output[-1] = (name, output[-1][1] + content["text"])
                    else:
                        output.append((name, content["text"]))
                    if not released and output == [("stdout", "before"), ("stderr", "warning")]:
                        gate.sendall(b"1")
                        released = True
                if content.get("execution_state") == "idle":
                    break
        if output != [("stdout", "before"), ("stderr", "warning"), ("stdout", "after")]:
            raise RuntimeError(f"Lost, reordered or duplicate stream messages {output}")
        reply = client.get_shell_msg(timeout=15)
        if reply["parent_header"]["msg_id"] != request or reply["content"]["status"] != "ok":
            raise RuntimeError("Missing reply after stream delivery")


def check(client):
    client.start_channels()
    try:
        client.wait_for_ready(timeout=15)
        request = client.execute("6 * 7")
        reply = client.get_shell_msg(timeout=15)
        if reply["parent_header"]["msg_id"] != request or reply["content"]["status"] != "ok":
            raise RuntimeError("Missing execute reply")
        result = None
        while True:
            message = client.get_iopub_msg(timeout=15)
            if message["parent_header"].get("msg_id") != request:
                continue
            if message["msg_type"] == "execute_result":
                result = message["content"]["data"]["text/plain"]
            if message["content"].get("execution_state") == "idle":
                break
        if result != "42":
            raise RuntimeError("Unexpected execution result")
        check_live_output(client)
    finally:
        client.stop_channels()


reports = Path("lab/notebook/target/surefire-reports")
report = ElementTree.parse(reports / "TEST-io.cortexj.notebook.NotebookRegressionTest.xml")
classpath = report.find(".//property[@name='java.class.path']").attrib["value"]
with TemporaryDirectory() as directory:
    command = ["java", "-cp", classpath, ".github/scripts/JupyterSmoke.java", directory]
    with Popen(command, stdin=PIPE, stdout=PIPE, text=True) as kernel:
        try:
            connection = kernel.stdout.readline().strip()
            if Path(connection) != Path(directory, "kernel.json"):
                raise RuntimeError("Kernel did not write the expected connection file")
            client = BlockingKernelClient(connection_file=connection)
            client.load_connection_file()
            check(client)
        finally:
            kernel.stdin.close()
            try:
                kernel.wait(timeout=10)
            finally:
                if kernel.poll() is None:
                    kernel.kill()
        if kernel.returncode != 0:
            raise RuntimeError("Kernel failed to shut down")
print("Reference client ready, Java returned 42 and streamed both channels before idle")
