"""Bind public search terms at execution time, never persist session tokens."""
from urllib.parse import urlsplit, urlunsplit, parse_qsl, urlencode

SEARCH_KEYS = frozenset({'q', 'query', 'keyword', 'search', 'wd', 'keywords'})


def validate_query(base_url, query_key):
    parsed = urlsplit(base_url)
    if (parsed.scheme not in {'http', 'https'} or not parsed.hostname or parsed.username or parsed.password
            or parsed.query or parsed.fragment or query_key not in SEARCH_KEYS):
        raise ValueError('搜索网址必须为不含凭证、参数或片段的固定 HTTP(S) 地址，并使用公开搜索参数')


def query_url(base_url, query_key, value):
    validate_query(base_url, query_key)
    if not isinstance(value, str) or not value.strip() or len(value) > 2000:
        raise ValueError('搜索词必须绑定本轮非空字符串（最多2000字符）')
    return base_url + '?' + urlencode({query_key: value})


def public_query_target(url):
    """Only unambiguous single public search parameters can be converted."""
    parsed = urlsplit(url)
    fields = parse_qsl(parsed.query, keep_blank_values=True)
    if len(fields) != 1 or fields[0][0] not in SEARCH_KEYS or not fields[0][1] or parsed.fragment:
        return None
    base = urlunsplit((parsed.scheme, parsed.netloc, parsed.path, '', ''))
    validate_query(base, fields[0][0])
    return base, fields[0][0]
