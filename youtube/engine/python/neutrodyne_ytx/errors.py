# SPDX-License-Identifier: Unlicense
"""Wire codes only leave Python. Extractor messages can contain signed URLs."""

import re
from enum import Enum

from yt_dlp.networking.exceptions import HTTPError, TransportError
from yt_dlp.utils import GeoRestrictedError


class Code(str, Enum):
    RATE_LIMITED = 'RATE_LIMITED'
    AGE_RESTRICTED = 'AGE_RESTRICTED'
    MEMBERS_ONLY = 'MEMBERS_ONLY'
    PRIVATE = 'PRIVATE'
    REGION_BLOCKED = 'REGION_BLOCKED'
    UPCOMING = 'UPCOMING'
    LIVE = 'LIVE'
    KIDS_ONLY = 'KIDS_ONLY'
    UNAVAILABLE = 'UNAVAILABLE'
    EXTRACTION = 'EXTRACTION'
    NETWORK = 'NETWORK'
    TIMEOUT = 'TIMEOUT'
    CANCELLED = 'CANCELLED'
    CURSOR_EXPIRED = 'CURSOR_EXPIRED'
    ENGINE_UNAVAILABLE = 'ENGINE_UNAVAILABLE'


class ShimError(Exception):
    def __init__(self, code, rate_signal=None):
        self.code = Code(code).value
        self.rate_signal = rate_signal
        super().__init__(self.code)


def _causes(error):
    """yt-dlp wraps HTTP/extractor failures in DownloadError.exc_info."""
    seen = set()
    while error is not None and id(error) not in seen:
        seen.add(id(error))
        yield error
        exc_info = getattr(error, 'exc_info', None)
        error = (exc_info[1] if exc_info else None) or getattr(error, 'cause', None) or error.__cause__


def classify_error(info=None, warnings=(), error=None):
    info = info or {}
    causes = list(_causes(error))
    text = '\n'.join([str(e) for e in causes] + list(warnings)).lower().replace('’', "'")
    # Only explicit throttling can pause every video. yt-dlp may swallow the HTTP
    # exception and retain only its warning when ignore_no_formats_error is set.
    if any(isinstance(e, HTTPError) and e.status == 429 for e in causes) or re.search(r'\bhttp (?:error )?429\b', text):
        return ShimError(Code.RATE_LIMITED, 'HTTP_429')
    if "confirm you're not a bot" in text or 'captcha challenge' in text:
        return ShimError(Code.RATE_LIMITED, 'BOT_CHECK')
    if ("this content isn't available, try again later" in text or
            re.search(r'\brate[ -]limited\b', text)):
        return ShimError(Code.RATE_LIMITED, 'SESSION_LIMIT')
    return ShimError(_other_failure(info, causes, text))


def _other_failure(info, causes, text):
    if (info.get('age_limit') or 0) >= 18 or 'confirm your age' in text or 'age-restricted' in text:
        return Code.AGE_RESTRICTED
    if info.get('availability') in ('subscriber_only', 'premium_only') or any(s in text for s in (
        'members-only', 'members only', 'join this channel', 'paid content', 'requires payment',
    )):
        return Code.MEMBERS_ONLY
    if info.get('availability') == 'private' or 'private video' in text:
        return Code.PRIVATE
    if any(isinstance(e, GeoRestrictedError) for e in causes) or any(s in text for s in (
        'not made this video available in your country', 'not available in your country', 'geo-restricted',
    )):
        return Code.REGION_BLOCKED
    if info.get('live_status') == 'is_upcoming':
        return Code.UPCOMING
    if info.get('live_status') in ('is_live', 'post_live'):
        return Code.LIVE
    if any(s in text for s in ('made for kids', 'made-for-kids')):
        return Code.KIDS_ONLY
    if 'video has been removed' in text or ('account' in text and 'terminated' in text) or any(
        isinstance(e, HTTPError) and e.status == 404 for e in causes
    ):
        return Code.UNAVAILABLE
    # A generic retry prompt is temporary even if prefixed with "Video unavailable".
    if 'try again later' in text:
        return Code.NETWORK
    if 'video unavailable' in text:
        return Code.UNAVAILABLE
    if any(isinstance(e, (TransportError, TimeoutError)) or isinstance(e, HTTPError) and e.status >= 500 for e in causes):
        return Code.NETWORK
    return Code.EXTRACTION
