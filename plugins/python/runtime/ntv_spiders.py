import inspect
import json
import os
import socket
import sys
import threading
import time
import types
from functools import wraps
from pathlib import Path
from requests.adapters import HTTPAdapter
from requests.exceptions import Timeout as RequestTimeout

os.environ.setdefault("SSL_CERT_FILE", str(Path(__file__).with_name("cacert.pem")))
_network_timeout = 12
socket.setdefaulttimeout(_network_timeout)

# Requests passes an explicit None to urllib3 when the crawler omits timeout.
# A blocked socket cannot reach the Python watchdog until it returns.
_send = HTTPAdapter.send


@wraps(_send)
def _send_with_timeout(adapter, request, stream=False, timeout=None, verify=True, cert=None, proxies=None):
    return _send(adapter, request, stream=stream, timeout=_network_timeout if timeout is None else timeout,
                 verify=verify, cert=cert, proxies=proxies)


HTTPAdapter.send = _send_with_timeout

_sessions = {}
_lock = threading.RLock()
_actions = {
    "homeContent", "homeVideoContent", "categoryContent", "detailContent",
    "searchContent", "playerContent", "liveContent", "action"
}
_proxy_limit = 16 * 1024 * 1024


def load(code, origin):
    module = types.ModuleType("ntv_user_spider")
    module.__file__ = origin
    exec(compile(code, origin, "exec"), module.__dict__)
    return module


def invoke_compatible(function, arguments):
    signature = inspect.signature(function)
    try:
        signature.bind(*arguments)
    except TypeError:
        signature.bind(*arguments[:-1])
        return function(*arguments[:-1])
    return function(*arguments)


def proxy(spider, request):
    function = getattr(spider, "localProxy", None) or getattr(spider, "proxy", None)
    if function is None:
        raise ValueError("Python spider has no local proxy")
    parts = function(request["params"])
    if not isinstance(parts, (list, tuple)) or len(parts) < 3:
        raise ValueError("Invalid Python proxy response")
    status, mime, body = parts[:3]
    headers = parts[3] if len(parts) > 3 else {}
    if isinstance(body, str):
        body = body.encode()
    elif isinstance(body, (dict, list)):
        body = json.dumps(body, ensure_ascii=False).encode()
    with open(request["output"], "wb") as output:
        if hasattr(body, "read"):
            try:
                remaining = _proxy_limit
                while chunk := body.read(32768):
                    remaining -= len(chunk)
                    if remaining < 0:
                        raise ValueError("Python proxy response is too large")
                    output.write(chunk)
            finally:
                body.close()
        elif body is not None:
            if not isinstance(body, (bytes, bytearray, memoryview)) or len(body) > _proxy_limit:
                raise ValueError("Invalid or oversized Python proxy response")
            output.write(body)
    return {"status": int(status), "mime": mime or "application/octet-stream",
            "headers": headers if isinstance(headers, dict) else {}}


def run(request):
    action = request["action"]
    if action == "ku9":
        module = load(request["source"], request.get("origin", "ku9.py"))
        result = module.main(request["item"])
        if isinstance(result, str):
            if result.startswith("#EXTM3U"):
                return {"m3u8": result}
            if result.lstrip().startswith("{"):
                return json.loads(result)
            return {"url": result}
        return result

    session = request["session"]
    if action == "init":
        if len(_sessions) >= 32:
            raise ValueError("Too many active Python spiders")
        spider = load(request["source"], request.get("origin", "spider.py")).Spider()
        spider.siteKey = request.get("siteKey", session)
        spider._ntv_proxy_url = request.get("proxyUrl", "")
        spider.init(request.get("extend", ""))
        _sessions[session] = spider
        return {}
    if action == "close":
        spider = _sessions.pop(session, None)
        if spider is not None and hasattr(spider, "destroy"):
            spider.destroy()
        return {}
    if action == "localProxy":
        return proxy(_sessions[session], request)
    if action not in _actions:
        raise ValueError("Invalid Python spider operation")
    spider = _sessions[session]
    function = getattr(spider, action)
    args = request.get("args", [])
    result = invoke_compatible(function, args) if action == "searchContent" else function(*args)
    return json.loads(result) if isinstance(result, str) else result


def dispatch(data):
    with _lock:
        deadline = time.monotonic() + (45 if sys.maxsize == 2**31 - 1 else 18)
        previous = sys.gettrace()
        checkpoints = 0

        def watchdog(frame, event, arg):
            nonlocal checkpoints
            checkpoints += 1
            if checkpoints % 128 == 0 and time.monotonic() > deadline:
                raise TimeoutError("Python spider timed out")
            return watchdog

        try:
            sys.settrace(watchdog)
            result = run(json.loads(data))
            if not isinstance(result, dict):
                raise TypeError("Python spider must return a dict")
            return json.dumps({"result": result}, ensure_ascii=False, allow_nan=False).encode()
        except ModuleNotFoundError as error:
            name = error.name or ""
            detail = "（" + name + "）" if name and all(part.isidentifier() for part in name.split(".")) else ""
            return json.dumps({"error": "Python 爬虫缺少依赖" + detail}, ensure_ascii=False).encode()
        except (TimeoutError, RequestTimeout):
            return json.dumps({"error": "Python 爬虫运行超时"}, ensure_ascii=False).encode()
        except Exception as error:
            return json.dumps({"error": "Python: " + type(error).__name__}, ensure_ascii=False).encode()
        finally:
            sys.settrace(previous)
