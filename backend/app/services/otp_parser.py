import re
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import cast

from app.core.config import settings

KEYWORDS = re.compile(
    r"验证码|校验码|动态码|确认码|安全码|语音码|口令|verification|access\s+code|passcode|otp|code",
    re.I,
)

CHINESE_DIGIT_MAP: dict[str, str] = {
    "零": "0",
    "〇": "0",
    "洞": "0",
    "一": "1",
    "壹": "1",
    "幺": "1",
    "么": "1",
    "二": "2",
    "贰": "2",
    "两": "2",
    "三": "3",
    "叁": "3",
    "四": "4",
    "肆": "4",
    "五": "5",
    "伍": "5",
    "六": "6",
    "陆": "6",
    "七": "7",
    "柒": "7",
    "拐": "7",
    "八": "8",
    "捌": "8",
    "九": "9",
    "玖": "9",
    "勾": "9",
}

_CHINESE_DIGIT_CHARS = "".join(CHINESE_DIGIT_MAP.keys())
_SINGLE_DIGIT_RUN = re.compile(
    rf"(?:[0-9{_CHINESE_DIGIT_CHARS}](?:[\s,，、\.。·\-]{{1,3}}[0-9{_CHINESE_DIGIT_CHARS}]){{3,7}})"
)
_CHINESE_DIGIT_SEQ = re.compile(rf"[{_CHINESE_DIGIT_CHARS}]{{4,8}}")
_SPACED_DIGITS = re.compile(r"(?<!\d)(\d(?:[\s,，、\.。·\-]{1,2}\d){3,7})(?!\d)")
_VOICE_NOISE_PREFIX = re.compile(r"(?:订单|金额|尾号|手机|号码|分机|座机|客服|热线)\s*\D{0,3}$")


@dataclass(frozen=True)
class VoiceOtpResult:
    code: str | None
    confidence: str  # "high" | "medium" | "low"
    normalized_text: str
    candidates: tuple[str, ...]
    repeat_count: int


def _translate_digit_run(text: str) -> str:
    digits: list[str] = []
    for ch in text:
        if ch.isdigit():
            digits.append(ch)
        elif ch in CHINESE_DIGIT_MAP:
            digits.append(CHINESE_DIGIT_MAP[ch])
    return "".join(digits)


def normalize_voice_transcript(text: str) -> str:
    """Normalize Chinese spoken digits and spaced digit sequences in ASR text."""
    if not text:
        return ""

    normalized = text.strip()

    def _replace_spaced(match: re.Match[str]) -> str:
        raw = match.group(0)
        digits = _translate_digit_run(raw)
        if 4 <= len(digits) <= 8:
            return digits
        return raw

    normalized = _SINGLE_DIGIT_RUN.sub(_replace_spaced, normalized)

    def _replace_cn_seq(match: re.Match[str]) -> str:
        digits = _translate_digit_run(match.group(0))
        if 4 <= len(digits) <= 8:
            return digits
        return match.group(0)

    normalized = _CHINESE_DIGIT_SEQ.sub(_replace_cn_seq, normalized)

    def _replace_arabic_spaced(match: re.Match[str]) -> str:
        digits = re.sub(r"\D+", "", match.group(1))
        if 4 <= len(digits) <= 8:
            return digits
        return match.group(0)

    normalized = _SPACED_DIGITS.sub(_replace_arabic_spaced, normalized)
    return normalized


def _split_repeated_concat(token: str) -> list[str]:
    """Split concatenated repeated broadcasts such as 482910482910 -> [482910, 482910]."""
    length = len(token)
    if length >= 8 and length % 2 == 0:
        half = length // 2
        if 4 <= half <= 8 and token[:half] == token[half:]:
            return [token[:half], token[half:]]
    if length >= 12 and length % 3 == 0:
        third = length // 3
        if 4 <= third <= 8 and token[:third] == token[third : 2 * third] == token[2 * third :]:
            return [token[:third], token[:third], token[:third]]
    return [token]


def extract_voice_code(transcript: str) -> VoiceOtpResult:
    """Extract OTP from voice-call ASR transcript with repeat-consistency scoring."""
    normalized = normalize_voice_transcript(transcript)
    if not normalized:
        return VoiceOtpResult(
            code=None,
            confidence="low",
            normalized_text="",
            candidates=(),
            repeat_count=0,
        )

    has_keyword = bool(KEYWORDS.search(normalized))
    raw_matches = list(re.finditer(r"(?<!\d)(\d{4,16})(?!\d)", normalized))
    candidates: list[str] = []
    for match in raw_matches:
        prefix = normalized[max(0, match.start() - 10) : match.start()]
        if _VOICE_NOISE_PREFIX.search(prefix):
            continue
        token = match.group(1)
        for part in _split_repeated_concat(token):
            if 4 <= len(part) <= 8:
                candidates.append(part)

    if not candidates:
        return VoiceOtpResult(
            code=None,
            confidence="low",
            normalized_text=normalized,
            candidates=(),
            repeat_count=0,
        )

    counts = Counter(candidates)
    repeated = [(code, count) for code, count in counts.items() if count >= 2]
    if repeated:
        repeated.sort(
            key=lambda item: (
                -item[1],
                0 if len(item[0]) == 6 else (1 if len(item[0]) == 4 else 2),
                candidates.index(item[0]),
            )
        )
        best_code, repeat_count = repeated[0]
        return VoiceOtpResult(
            code=best_code,
            confidence="high" if has_keyword else "medium",
            normalized_text=normalized,
            candidates=tuple(candidates),
            repeat_count=repeat_count,
        )

    if has_keyword:
        best_code = min(
            candidates,
            key=lambda candidate: (
                0 if len(candidate) == 6 else (1 if len(candidate) == 4 else 2),
                candidates.index(candidate),
            ),
        )
        return VoiceOtpResult(
            code=best_code,
            confidence="medium",
            normalized_text=normalized,
            candidates=tuple(candidates),
            repeat_count=1,
        )

    # Many voice-OTP IVRs read the code only once, or the call recorder only
    # captures the tail of the announcement (no "验证码" keyword). When the whole
    # transcript contains exactly ONE plausible 4-8 digit token and no obvious
    # phone-number / order-amount context, accept it as medium confidence so the
    # code still enters the OTP pool for WS/HTTP scripts.
    # Guard: if a 11-digit mainland mobile number is present, never guess digits
    # out of it; if only one unique 4-8 digit candidate exists, use it.
    unique_candidates = list(dict.fromkeys(candidates))
    has_mobile_number = bool(re.search(r"(?<!\d)1[3-9]\d{9}(?!\d)", normalized))
    if not has_mobile_number and len(unique_candidates) == 1:
        only = unique_candidates[0]
        # Avoid pure landline/service numbers in obvious phone-number contexts.
        if not re.search(r"(?:电话|来电|拨打|热线|客服)\s*\D{0,4}" + re.escape(only), normalized):
            return VoiceOtpResult(
                code=only,
                confidence="medium",
                normalized_text=normalized,
                candidates=tuple(candidates),
                repeat_count=1,
            )

    return VoiceOtpResult(
        code=None,
        confidence="low",
        normalized_text=normalized,
        candidates=tuple(candidates),
        repeat_count=1,
    )


def extract_code(body: str) -> str | None:
    if not KEYWORDS.search(body):
        return None
    candidates = cast(list[str], re.findall(r"(?<!\d)\d{4,8}(?!\d)", body))
    for candidate in candidates:
        if re.search(rf"(?:订单|金额)\s*\D{{0,3}}{re.escape(candidate)}", body):
            continue
        return candidate
    voice_result = extract_voice_code(body)
    if voice_result.code is not None:
        return voice_result.code
    return None


def code_expiry() -> datetime:
    return datetime.now(timezone.utc) + timedelta(seconds=settings.otp_ttl_seconds)
