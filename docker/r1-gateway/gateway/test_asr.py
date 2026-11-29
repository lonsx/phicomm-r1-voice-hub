"""冒烟测试：python test_asr.py <网关地址> <wav文件>  或  --tts '你好'"""
import sys, urllib.request, uuid

def main():
    base = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8090"
    if len(sys.argv) >= 4 and sys.argv[2] == "--tts":
        req = urllib.request.Request(f"{base}/tts?text={urllib.parse.quote(sys.argv[3])}", data=b"", method="POST")
        with urllib.request.urlopen(req, timeout=60) as r:
            open("tts_out.wav", "wb").write(r.read())
        print("OK -> tts_out.wav")
        return
    wav = sys.argv[2]
    fname = wav.replace("\\", "/").rsplit("/", 1)[-1]
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"{fname}\"\r\n"
            f"Content-Type: application/octet-stream\r\n\r\n").encode() + open(wav, "rb").read() + f"\r\n--{boundary}--\r\n".encode()
    req = urllib.request.Request(f"{base}/asr", data=body, method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"})
    print(urllib.request.urlopen(req, timeout=30).read().decode())

if __name__ == "__main__":
    import urllib.parse
    main()
