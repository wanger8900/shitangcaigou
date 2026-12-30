"""物品默认分类映射、名称规范化与分类解析（R8 口径）。

口径说明（2026-12-28 业务核对）：
    - 内置分类只有四类：水产类、肉类、米面粮油、其他；后续允许用户手动新增自定义
      分类，因此后端不再把 category 限定在固定枚举内，只做非空、trim、长度（<=20）
      校验。
    - 默认“物品名 → 分类”映射来自随项目发布的 `item_category_defaults.json`，
      不在代码里手抄词条；后续只更新该 JSON。
    - 匹配规则：只移除物品名中的所有空白字符（含换行、全角空格）后精确匹配；
      保留原始物品名，不做关键词推断，不合并近义词（如“廋肉/瘦肉”是两个独立 key）。

本模块不依赖存储层，校验失败抛出 `ValueError`，由调用方（存储层）包装为业务异常，
避免循环依赖。
"""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

_DEFAULTS_FILE = Path(__file__).resolve().parent / "item_category_defaults.json"
_MAX_CATEGORY_LENGTH = 20
_FALLBACK_CATEGORY = "其他"

_WHITESPACE_RE = re.compile(r"\s+")


def _load_defaults() -> dict[str, Any]:
    if not _DEFAULTS_FILE.exists():
        return {"categories": [], "row_counts": {}, "unique_item_count": 0, "mapping": {}}
    with _DEFAULTS_FILE.open(encoding="utf-8") as fh:
        return json.load(fh)


_DEFAULTS = _load_defaults()


def normalize_name(name: Any) -> str:
    """移除物品名中的所有空白字符（含换行、制表符、全角空格）后返回。"""
    if not isinstance(name, str):
        return ""
    return _WHITESPACE_RE.sub("", name)


#: 内置分类（顺序以 JSON 为准）。
BUILTIN_CATEGORIES: tuple[str, ...] = tuple(_DEFAULTS.get("categories", []))
#: 各内置分类在原始工作簿中的计数（仅作核对/展示，不参与校验）。
ROW_COUNTS: dict[str, int] = dict(_DEFAULTS.get("row_counts", {}))
#: 唯一物品词条数（以 JSON 为准）。
UNIQUE_ITEM_COUNT: int = int(_DEFAULTS.get("unique_item_count", 0))

#: 归一化名 → 分类 的运行时索引；JSON key 本身已归一化，这里再归一化一次兜底。
_MAPPING: dict[str, str] = {
    normalize_name(key): value
    for key, value in _DEFAULTS.get("mapping", {}).items()
    if isinstance(value, str)
}


def default_category_for_name(name: Any) -> str | None:
    """按默认映射表查找物品分类；未命中返回 None（不在这里兜底“其他”）。"""
    return _MAPPING.get(normalize_name(name))


def resolve_category(stored: Any, name: Any) -> str:
    """解析详情展示用分类。

    优先级：已持久化分类（非空）> 默认映射表（按归一化名精确匹配）> 兜底“其他”。
    历史 NULL/空分类行也可正常输出；原始幂等比较仍按数据库中保存的 NULL/已存值处理，
    不在本函数里把 NULL 改写为“其他”后回写。
    """
    stored_text = stored.strip() if isinstance(stored, str) else ""
    if stored_text:
        return stored_text
    mapped = default_category_for_name(name)
    return mapped if mapped is not None else _FALLBACK_CATEGORY


def normalize_category(value: Any) -> str | None:
    """规范化入站分类。

    - None / 空串 / 纯空白 → None（表示未指定分类，不强制写成“其他”参与幂等比较）。
    - 非空只做 trim 与长度校验，不限制枚举；后续用户新增的自定义分类可直接保存。
    """
    if value is None:
        return None
    if not isinstance(value, str):
        raise ValueError("分类必须是字符串")
    text = value.strip()
    if text == "":
        return None
    if len(text) > _MAX_CATEGORY_LENGTH:
        raise ValueError(f"分类长度不能超过 {_MAX_CATEGORY_LENGTH} 个字符")
    return text
