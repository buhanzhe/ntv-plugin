"""Baseline CatVod Python Spider contract."""

import json
import re
from urllib.parse import urlencode

import requests


class Spider:
    def init(self, extend=""):
        self.extend = extend

    def homeContent(self, filter):
        return {"class": []}

    def homeVideoContent(self):
        return {"list": []}

    def categoryContent(self, tid, pg, filter, extend):
        return {"list": []}

    def detailContent(self, ids):
        return {"list": []}

    def searchContent(self, key, quick, pg="1"):
        return {"list": []}

    def playerContent(self, flag, id, vipFlags):
        return {"url": id, "parse": 0}

    def destroy(self):
        pass

    def getProxyUrl(self, local=True):
        url = getattr(self, "_ntv_proxy_url", "")
        return url + "?do=py" if url else "proxy://do=py"

    def proxyUrl(self, params=None, local=True):
        url = self.getProxyUrl(local)
        if not params:
            return url
        query = {key: value for key, value in params.items() if key not in ("do", "siteKey")}
        return url + ("&" + urlencode(query) if query else "")

    def getCache(self, key):
        return getattr(self, "_ntv_cache", {}).get(key)

    def setCache(self, key, value):
        if not hasattr(self, "_ntv_cache"):
            self._ntv_cache = {}
        if len(str(value)) <= 65536 and (key in self._ntv_cache or len(self._ntv_cache) < 16):
            self._ntv_cache[key] = value
            return "ok"
        return "fail"

    def fetch(self, url, headers=None, params=None, cookies=None, timeout=12, **kwargs):
        return requests.get(url, headers=headers, params=params, cookies=cookies, timeout=timeout, **kwargs)

    def post(self, url, data=None, headers=None, cookies=None, timeout=12, **kwargs):
        return requests.post(url, data=data, headers=headers, cookies=cookies, timeout=timeout, **kwargs)

    def regStr(self, source, pattern, group=1):
        match = re.search(pattern, source)
        return match.group(group) if match else ""

    def log(self, message):
        print(json.dumps(message, ensure_ascii=False) if isinstance(message, (dict, list)) else message)
