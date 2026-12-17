import re


_PRIVATE_PARTS = re.compile(
    r"\bBearer[ \t]+[A-Za-z0-9._~+/=-]+"
    r"|\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b"
    r"|(?:api[_ -]?key|access[_ -]?token|password|secret|密码|密钥|令牌|银行卡号|SN|序列号)"
    r"[ \t]*[:：=][ \t]*[^\s，。；,;]+"
    r"|[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}"
    r"|(?<![0-9])(?:\+?86[ -]?)?1[3-9][0-9]{9}(?![0-9])"
    r"|(?<![0-9])[1-9][0-9]{16}[0-9X](?![0-9A-Z])"
    r"|(?<![A-Z0-9_-])SP(?:-[A-F0-9]{29}|[0-9]{10})(?![A-Z0-9_-])",
    re.IGNORECASE,
)


def redact_dependency_text(text: str) -> str:
    """Remove recognized identifiers and credentials from text leaving the workflow."""
    return _PRIVATE_PARTS.sub("[已脱敏]", text)
