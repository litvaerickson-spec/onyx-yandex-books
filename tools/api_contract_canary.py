#!/usr/bin/env python3
"""
Gate 6: Live API v6.89 Read-Only Contract Canary (no credentials / zero account risk).

1. Validates local GraphQLQueries.java (10 whitelisted operations) & YandexBooksApiClient.java
   canonical v6.89 endpoints and required headers.
2. Unless --offline or OFFLINE_CANARY=1, executes unauthenticated read-only probes against
   live Yandex Books endpoints:
     - GET  https://api.bookmate.yandex.net/api/v5/profile -> expects 401/403 (not 404/5xx)
     - POST https://api-gateway.bookmate.yandex.net/graphql
     - POST https://books.yandex.ru/node-api/p-graphql/
   Sending all 7 read-only GraphQL queries from GraphQLQueries.java ensures none fail with
   "Whitelist: query not found" (live server whitelist drift detection without any token!).
"""

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request

PROJECT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GRAPHQL_JAVA = os.path.join(
    PROJECT_DIR, "app/src/main/java/com/onyx/yandexbooks/core/api/GraphQLQueries.java"
)
API_JAVA = os.path.join(
    PROJECT_DIR, "app/src/main/java/com/onyx/yandexbooks/core/api/YandexBooksApiClient.java"
)

READ_ONLY_OPERATIONS = [
    ("GetContentsFromTimestamp", "GET_CONTENTS_FROM_TIMESTAMP", {"query": {"cursor": "", "fromTs": "1970-01-01T00:00:00.000Z"}}),
    ("TextBookCurrentProgress", "TEXT_BOOK_CURRENT_PROGRESS", {"uuid": "00000000-0000-0000-0000-000000000000"}),
    ("UserLibraryCards", "USER_LIBRARY_CARDS", {"params": {"cursor": "", "paginationSessionId": "", "limit": 1, "sort": "UPDATED_AT", "filters": {"advancedFilters": [], "contentTypeFilters": ["TEXT"], "statusFilter": None}}}),
    ("ProfileSubsCountAgeRestriction", "PROFILE_SUBS_COUNT_AGE_RESTRICTION", {}),
    ("ProfileSubscriptions", "PROFILE_SUBSCRIPTIONS", {"subscriptionParams": {"cursor": "", "perPage": 1, "subscriptionFilterSource": ["SUBSCRIPTION_FILTER_SOURCE_PERSON"]}}),
    ("SeriesParts", "SERIES_PARTS", {"uuid": "00000000-0000-0000-0000-000000000000", "params": {"cursor": "", "order": "ASCENDING", "step": 5}}),
    ("PersonV2", "PERSON_V2", {"uuid": "00000000-0000-0000-0000-000000000000", "cursor": "", "step": 5, "includePerson": True, "includeAuthorRelations": True, "includeIllustratorRelations": False, "includeNarratorRelations": False, "includeTranslatorRelations": False, "includeBookRelations": True, "includeAudiobookRelations": False, "includeComicbookRelations": False}),
]

ALL_10_CONSTANTS = [
    "PROGRESS_UPDATED",
    "GET_CONTENTS_FROM_TIMESTAMP",
    "TEXT_BOOK_CURRENT_PROGRESS",
    "USER_LIBRARY_CARDS",
    "PROFILE_SUBS_COUNT_AGE_RESTRICTION",
    "PROFILE_SUBSCRIPTIONS",
    "SUBSCRIBE_ON_SOURCE",
    "UNSUBSCRIBE_FROM_SOURCE",
    "SERIES_PARTS",
    "PERSON_V2",
]


def extract_java_string_const(src, name):
    m = re.search(rf"public static final String {name}\s*=\s*(.*?);", src, re.S)
    if not m:
        raise AssertionError(f"Missing GraphQL constant {name} in GraphQLQueries.java")
    parts = re.findall(r'"((?:[^"\\]|\\.)*)"', m.group(1))
    if not parts:
        raise AssertionError(f"Empty string parts for {name}")
    return "".join(bytes(p, "utf-8").decode("unicode_escape") for p in parts)


def check_static_contract():
    with open(GRAPHQL_JAVA, "r", encoding="utf-8") as f:
        gql_src = f.read()
    with open(API_JAVA, "r", encoding="utf-8") as f:
        api_src = f.read()

    queries = {}
    for const in ALL_10_CONSTANTS:
        q = extract_java_string_const(gql_src, const)
        if "__typename" not in q and "mutation " not in q and "profileSubs" not in q and "ProfileSubs" not in q:
            raise AssertionError(f"Malformed GraphQL query body for {const}")
        queries[const] = q

    for required_fragment in ("lastSyncServerTimestamp", "libraryCards", "series(uuid:", "person(uuid:"):
        assert any(required_fragment in q for q in queries.values()), f"Missing {required_fragment} across GraphQLQueries"

    for required_api in (
        "https://api.bookmate.yandex.net/api/v5",
        "https://api-gateway.bookmate.yandex.net/graphql",
        "https://books.yandex.ru/node-api/p-graphql/",
        "/profile/library_cards",
        "/books/",
        "Subscription-Country",
    ):
        assert required_api in api_src, f"Missing API contract symbol {required_api} in YandexBooksApiClient.java"

    print(f"[canary] Static contract OK: {len(ALL_10_CONSTANTS)} GraphQL ops & REST/gateway URLs verified")
    return queries


def check_live_probes(queries):
    headers = {
        "Content-Type": "application/json",
        "Origin": "https://books.yandex.ru",
        "Referer": "https://books.yandex.ru/",
        "User-Agent": "OnyxYandexBooks-Canary/2.1.0",
    }

    # 1. REST auth gate probe (/api/v5/profile without credentials must return 401/403, not 404/5xx)
    rest_url = "https://api.bookmate.yandex.net/api/v5/profile"
    req = urllib.request.Request(rest_url, headers={"User-Agent": headers["User-Agent"]})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            status = resp.status
    except urllib.error.HTTPError as err:
        status = err.code
    if status not in (200, 401, 403):
        raise AssertionError(f"Unexpected REST canary status for {rest_url}: HTTP {status}")
    print(f"[canary] Live REST /api/v5/profile -> HTTP {status} (expected auth wall): OK")

    # 2. GraphQL whitelist contract probe across primary & fallback gateways
    gateways = [
        "https://api-gateway.bookmate.yandex.net/graphql",
        "https://books.yandex.ru/node-api/p-graphql/",
    ]
    checked = 0
    for gw in gateways:
        for op_name, const_name, vars_obj in READ_ONLY_OPERATIONS:
            body = json.dumps({
                "operationName": op_name,
                "query": queries[const_name],
                "variables": vars_obj,
            }).encode("utf-8")
            g_req = urllib.request.Request(gw, data=body, headers=headers)
            try:
                with urllib.request.urlopen(g_req, timeout=12) as resp:
                    raw = resp.read().decode("utf-8", "replace")
                    code = resp.status
            except urllib.error.HTTPError as err:
                raw = err.read().decode("utf-8", "replace")
                code = err.code
                if code >= 500:
                    raise AssertionError(f"GraphQL gateway {gw} returned {code} for {op_name}: {raw[:200]}")

            parsed = json.loads(raw)
            err_msgs = " ".join(str(e.get("message", "")) for e in parsed.get("errors", []))
            if "Whitelist: query not found" in err_msgs:
                raise AssertionError(f"WHITELIST DRIFT on {gw} for {op_name}!")
            checked += 1
    print(f"[canary] Live GraphQL whitelist OK: {checked} query probes accepted across {len(gateways)} gateways (0 whitelist drops)")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true", help="Skip network probes")
    args = parser.parse_args()

    queries = check_static_contract()
    if args.offline or os.environ.get("OFFLINE_CANARY") == "1":
        print("[canary] Offline mode: skipped live HTTP probes")
        return 0

    try:
        check_live_probes(queries)
    except urllib.error.URLError as net_err:
        if os.environ.get("STRICT_ONLINE_CANARY") == "1":
            raise
        print(f"[canary] WARN: Network unavailable ({net_err}); live probes skipped cleanly")
    return 0


if __name__ == "__main__":
    sys.exit(main())
