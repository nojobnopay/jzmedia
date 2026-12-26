"""Shared conversation limits and content safeguards for 小映."""
import re
from typing import Annotated

from pydantic import BaseModel, ConfigDict, StringConstraints


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


Question = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=500)]
Answer = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=1600)]


class Turn(StrictModel):
    question: Question
    answer: Answer


ANSWER_GUIDANCE = """可以回答一般知识问题，讨论影视、设备和技术原理，帮助比较选项或分析用户遇到的问题。
先回答用户真正想问的事。一般知识可用已有知识解释，涉及 jzmedia 的功能、入口、限制和操作只依据本版资料。
分清用户描述的现象、可能的原因和已验证的结果。看不到用户的屏幕、文件、片库、日志和实际配置，也不能联网查证。
排障时结合上下文，接着用户已经试过的步骤往下分析。优先讲清最可能的一两个原因，给一个低风险的验证办法，
说明不同结果各意味着什么。缺关键信息时只追问最有用的一点。不要照抄整段手册，不要用无关的操作介绍代替回答。
近期对话中的诊断摘要只用来解释上次结果，不代表当前状态或操作授权。不能声称亲自检查、修改或解决了问题。
不要求用户提供凭据、地址、私有路径或完整日志。正文用自然的中文纯文本，不写网址、命令或 Markdown 链接。"""


# Pasted credentials, service URLs and local filesystem locations belong in the
# ordinary settings form. A browser may omit the scheme when copying a URL.
_PRIVATE = re.compile(
    r"(?:https?|smb|nfs|socks5h?)://|(?<![A-Za-z0-9])(?:~?/[^\s/]|[a-z]:[\\/])|\\\\"
    r"|(?<![a-z0-9.-])(?:[a-z0-9-]+\.)+[a-z]{2,}(?::\d{1,5}|/)|[a-z][a-z0-9-]*:\d{1,5}/"
    r"|(?:api[ _-]?key|token|secret|passw(?:or)?d|authorization|密钥|密码|令牌|凭据|口令)"
    r"\s*(?:[：:=]|(?:是|为|用|换成|改成|设置成|设置为|is\b)\s*\S|\s+[a-z0-9_/-]{5,})"
    r"|(?<![a-z0-9])(?:bearer|basic)\s+[a-z0-9+/._=-]+|(?<![a-z0-9])(?:sk|ghp)[-_][a-z0-9_-]{5,}"
    r"|[a-z0-9_+/=-]{28,}|(?<![0-9.])(?:\d{1,3}\.){3}\d{1,3}(?![0-9.])"
    r"|[a-z][a-z0-9_]{2,}\s*=\s*\S|-----BEGIN [A-Z ]*PRIVATE KEY-----",
    re.IGNORECASE,
)
UNVERIFIED_LINK = re.compile(r"(?:https?|javascript|data|file|smb):|\]\s*\(|</?[a-z][^>]*>", re.IGNORECASE)


def contains_private_text(text):
    return bool(_PRIVATE.search(text))


def public_history(history):
    """Keep a sensitive question and its answer together on the server, without blocking later turns."""
    return [turn.model_dump() for turn in history
            if not contains_private_text(turn.question) and not contains_private_text(turn.answer)]
