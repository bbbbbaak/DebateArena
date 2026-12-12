# -*- coding: utf-8 -*-
"""
双AI对抗辩论核心逻辑（Chaquopy 内运行）
职责：
  1. 调用 OpenAI 兼容 Chat Completions API
  2. 多路密钥轮换（429/401/404/空回复自动切换）
  3. 正方/反方/裁判三模型对抗
  4. 战场维度轮换 + 空回复检测 + 备用模型池
入口：debate(topic, rounds, cfg) -> dict
"""
import json
import re
import time
import requests

# 模型组合（按需可被界面覆盖）
MODEL_PRO = "DeepSeek-V4.1-Flash"      # 正方
MODEL_CON = "Qwen3.8-Flash-Next"      # 反方
MODEL_JUDGE = "Gemma-4-31B-IT"        # 裁判

BACKUP_POOL = [
    "DeepSeek-V4-Flash",
    "Qwen3.8-27B",
    "Qwen4-35B-A3B",
    "Hy4-flash",
]

# 战场维度列表（至少5个技术/产业维度），按 (rnd-1) % len 轮换
BATTLE = [
    "经济成本与商业落地可行性",
    "技术成熟度与工程可用性",
    "社会伦理与法律合规风险",
    "能源消耗与气候环境影响",
    "产业链自主可控与地缘博弈",
    "短期收益与长期演进路径",
]

# 请求参数
TEMPERATURE = 0.95
TOP_P = 0.95
PRESENCE_PENALTY = 0.55
FREQUENCY_PENALTY = 0.15
TIMEOUT = 180
MAX_RETRY = 3

# 乱码检测：非中英数符号占比 > 8% 判定为乱码
_GARBAGE_RE = re.compile(r'[^\u4e00-\u9fffA-Za-z0-9\s，。！？、：；“”‘’（）《》\-\.,!?;:()"\'%℃±×/]')


class DebateError(Exception):
    pass


def _is_garbage(text):
    if not text or not text.strip():
        return True
    stripped = re.sub(r'\s+', '', text)
    if len(stripped) < 4:
        return True
    bad = len(_GARBAGE_RE.findall(stripped))
    return bad / len(stripped) > 0.08


def _pick_key(keys, idx):
    """从 keys 列表中取第 idx 个，idx 越界则取余。"""
    if not keys:
        raise DebateError("没有可用 API Key")
    return keys[idx % len(keys)]


def _chat_once(base_url, api_key, model, messages, max_tokens, extra=None):
    """
    单次调用 Chat Completions。失败抛异常；成功返回 content 字符串。
    extra: 备用请求字段 dict。
    """
    url = base_url.rstrip('/') + "/chat/completions"
    headers = {
        "Authorization": "Bearer " + api_key,
        "Content-Type": "application/json",
    }
    payload = {
        "model": model,
        "messages": messages,
        "temperature": TEMPERATURE,
        "top_p": TOP_P,
        "presence_penalty": PRESENCE_PENALTY,
        "frequency_penalty": FREQUENCY_PENALTY,
        "max_tokens": max_tokens,
        "stream": False,
    }
    if extra:
        payload.update(extra)

    resp = requests.post(url, headers=headers, json=payload, timeout=TIMEOUT)
    code = resp.status_code
    if code == 429 or code == 401 or code == 404:
        raise DebateError("HTTP %d (需要轮换密钥)" % code)
    if code != 200:
        raise DebateError("HTTP %d: %s" % (code, resp.text[:200]))
    try:
        data = resp.json()
    except Exception as e:
        raise DebateError("响应不是合法 JSON: %s" % e)
    try:
        content = data["choices"][0]["message"]["content"]
    except Exception:
        raise DebateError("响应缺少 choices/message/content 字段")
    return content


def _chat_with_rotation(base_url, keys, model, messages, max_tokens, extra=None):
    """
    带密钥轮换 + 空回复/乱码重试 + 备用模型池的完整调用。
    """
    last_err = None
    keys = list(keys)
    key_idx = 0
    attempts = 0

    # 外层：尝试主模型；失败后走备用池
    model_chain = [model] + [m for m in BACKUP_POOL if m != model]

    for mi, m in enumerate(model_chain):
        for try_i in range(MAX_RETRY):
            attempts += 1
            key = _pick_key(keys, key_idx)
            try:
                content = _chat_once(base_url, key, m, messages, max_tokens, extra)
                if _is_garbage(content):
                    raise DebateError("空回复或乱码")
                return content
            except DebateError as e:
                last_err = str(e)
                # 密钥/HTTP错误 -> 切换密钥
                if "HTTP" in str(e) or "401" in str(e) or "404" in str(e):
                    key_idx += 1
                # 其它错误（超时/网络/乱码）继续同一密钥重试
            except Exception as e:
                last_err = str(e)
            time.sleep(0.6 + try_i * 0.4)
        # 主模型耗尽重试后，尝试下一个备用模型，密钥从头再来
        key_idx = 0

    raise DebateError("所有模型/密钥均失败，最后错误: %s" % last_err)


def _sys_msg(text):
    return {"role": "system", "content": text}


def _user_msg(text):
    return {"role": "user", "content": text}


def _assistant_msg(text):
    return {"role": "assistant", "content": text}


# ---------------- 提示词 ----------------
A_SYS = """你是一名顶级辩论赛的正方辩手，立场坚定地为议题正方辩护。
当前议题立场：正方（甲）。
硬性规则（必须逐条遵守）：
1. 你每轮的发言，第一句必须复述反方上一轮最锋利的问题，并正面回答它。
2. 全程禁用以下措辞：你说得对 / 有道理 / 我同意 / 确实 / 某种程度上 / 这取决于 / 不可否认 / 当然 / 必须指出。
3. 每轮必须给出1-2个可核数字，数字须指明统计口径，或明确标注"估算"；禁止虚构任何真实人名。
4. 每轮必须引入一个对方此前没有触碰过的新角度，不得用"生态/赋能/升级"这类空词收尾。

本轮主线维度：由系统注入，请围绕该维度展开，但不要脱离议题本身。"""

B_SYS = """你是一名顶级辩论赛的反方辩手，立场坚定地为议题反方辩护。
当前议题立场：反方（乙）。
硬性规则（必须逐条遵守）：
1. 你每轮的发言，第一句必须引用对方原话连续5个字（用中文引号"…"括起），并指出其中最薄弱的环节。
2. 全程禁用任何让步措辞：虽然 / 尽管 / 不可否认 / 某种程度上 / 你说得对 / 有道理。
3. 每轮必须给出1-2个可核数字（须指明口径或标注"估算"）。
4. 每轮必须点名追问对方上一轮回避掉的问题，且不许更换话题。
5. 对方一旦给出数字，你必须在当轮拆解它的统计口径、数据时效或"以偏概全"的毛病。

本轮主线维度：由系统注入，请围绕该维度展开，但不要脱离议题本身。"""

JUDGE_SYS = """你是辩论赛的主裁判，输出必须为中文，且只输出三段，不要任何寒暄或总起：
第一段【论证强度】：指名是"甲（正方）"还是"乙（反方）"论证更强，用一句理由。
第二段【致命漏洞】：指出输方最致命的逻辑漏洞，必须引用对方原话连续8个字（用引号括起）。
第三段【各自回避】：分别用一句指向具体内容，说明甲、乙各自回避了什么议题。
严格三段式，段内不要加序号以外的废话。"""


def debate(topic, rounds, cfg):
    """
    cfg: dict
      base_url: str
      keys: [str, str, str] 至少1个
      model_pro / model_con / model_judge: 可覆盖默认
    rounds: int 1-10
    topic: str 议题
    返回 dict: {ok, log, result, error}
    """
    base_url = cfg.get("base_url", "").strip()
    keys = [k.strip() for k in cfg.get("keys", []) if k and k.strip()]
    if not base_url:
        raise DebateError("Base URL 为空")
    if not keys:
        raise DebateError("至少需要 1 个 API Key")

    model_pro = cfg.get("model_pro") or MODEL_PRO
    model_con = cfg.get("model_con") or MODEL_CON
    model_judge = cfg.get("model_judge") or MODEL_JUDGE

    log = []
    result_lines = []
    result_lines.append("# 双AI对抗辩论报告\n")
    result_lines.append("**议题：** %s\n" % topic)
    result_lines.append("**轮数：** %d\n" % rounds)
    result_lines.append("**正方（甲）：** %s\n" % model_pro)
    result_lines.append("**反方（乙）：** %s\n" % model_con)
    result_lines.append("**裁判：** %s\n" % model_judge)
    result_lines.append("---\n")

    pro_history = []
    con_history = []

    for rnd in range(1, rounds + 1):
        dimension = BATTLE[(rnd - 1) % len(BATTLE)]
        log.append("=== 第 %d 轮 | 主线维度：%s ===" % (rnd, dimension))

        # ---- 正方发言 ----
        a_messages = [_sys_msg(A_SYS + "\n\n本轮主线维度：" + dimension)]
        a_messages.append(_user_msg("辩论议题：" + topic))
        # 注入反方上一轮发言（累积对抗）
        if con_history:
            a_messages.append(_assistant_msg(con_history[-1]["content"]))
            a_messages.append(_user_msg("请基于以上反方最新发言作答，第一句先复述并回应其最锋利的问题。"))
        else:
            a_messages.append(_user_msg("请代表正方发表开场立论。"))

        pro_text = _chat_with_rotation(base_url, keys, model_pro, a_messages, 4000)
        pro_history.append({"role": "pro", "content": pro_text})
        log.append("【甲｜正方】\n" + pro_text)
        result_lines.append("## 第 %d 轮｜主线：%s\n" % (rnd, dimension))
        result_lines.append("### 甲（正方）\n\n%s\n" % pro_text)

        # ---- 反方发言 ----
        b_messages = [_sys_msg(B_SYS + "\n\n本轮主线维度：" + dimension)]
        b_messages.append(_user_msg("辩论议题：" + topic))
        # 注入正方最新发言，反方必须引用其原话
        b_messages.append(_assistant_msg(pro_history[-1]["content"]))
        b_messages.append(_user_msg("请基于以上正方发言作答，第一句引用对方原话5字并指出最薄弱处，拆解其数字。"))

        con_text = _chat_with_rotation(base_url, keys, model_con, b_messages, 4000)
        con_history.append({"role": "con", "content": con_text})
        log.append("【乙｜反方】\n" + con_text)
        result_lines.append("### 乙（反方）\n\n%s\n" % con_text)
        result_lines.append("---\n")

    # ---- 裁判判决 ----
    log.append("=== 裁判判决 ===")
    j_messages = [_sys_msg(JUDGE_SYS)]
    j_messages.append(_user_msg("辩论议题：" + topic))
    j_messages.append(_user_msg("正方（甲）全部发言：\n" + "\n\n".join(h["content"] for h in pro_history)))
    j_messages.append(_user_msg("反方（乙）全部发言：\n" + "\n\n".join(h["content"] for h in con_history)))
    j_messages.append(_user_msg("请给出三段式判决。"))

    verdict = _chat_with_rotation(base_url, keys, model_judge, j_messages, 1600)
    log.append("【裁判】\n" + verdict)
    result_lines.append("## 🏛 裁判判决\n\n%s\n" % verdict)

    full = "\n".join(result_lines)
    return {
        "ok": True,
        "log": "\n\n".join(log),
        "result": full,
        "error": None,
    }
