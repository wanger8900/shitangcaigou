"""第三阶段导出：真正的 .xlsx 工作簿（openpyxl）与按日期归档的照片 ZIP。"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import re
import zipfile
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from pathlib import Path
from typing import Any

from openpyxl import Workbook
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

__all__ = ["build_excel_workbook", "build_photos_zip", "EXCEL_SHEETS"]

EXCEL_SHEETS = ["导出说明", "明细", "汇总", "数量核对", "异常", "垫付报销", "更正记录"]
_HEADER_FILL = PatternFill("solid", fgColor="1F5E4B")
_HEADER_FONT = Font(bold=True, color="FFFFFF")
_TOTAL_FILL = PatternFill("solid", fgColor="E8F1EC")
_TITLE_FONT = Font(bold=True, size=14, color="1F5E4B")


def _money_number(value: str | None) -> float | None:
    if value is None:
        return None
    try:
        return float(Decimal(str(value)))
    except (InvalidOperation, ValueError):
        return None


def _qty_number(value: Any) -> float | int | None:
    if value is None or value == "":
        return None
    try:
        number = Decimal(str(value))
    except (InvalidOperation, ValueError):
        return None
    if number == number.to_integral():
        return int(number)
    return float(number)


_BEIJING_TZ = timezone(timedelta(hours=8))


def _quoted_datetime(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
        if dt.tzinfo is not None:
            dt = dt.astimezone(_BEIJING_TZ).replace(tzinfo=None)
        return dt
    except ValueError:
        return None


def _append_sheet(
    ws,
    headers: list[str],
    rows: list[list[Any]],
    *,
    money_cols: set[int] | None = None,
    qty_cols: set[int] | None = None,
    date_cols: set[int] | None = None,
    widths: dict[int, int] | None = None,
) -> None:
    money_cols = money_cols or set()
    qty_cols = qty_cols or set()
    date_cols = date_cols or set()
    header_row = ws.max_row + 1 if (ws.max_row > 1 or ws["A1"].value is not None) else 1
    for col_idx, header in enumerate(headers, start=1):
        ws.cell(row=header_row, column=col_idx, value=header)
    for cell in ws[header_row]:
        cell.fill = _HEADER_FILL
        cell.font = _HEADER_FONT
        cell.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)
    next_row = header_row + 1
    for row in rows:
        for col_idx, value in enumerate(row, start=1):
            ws.cell(row=next_row, column=col_idx, value=value)
        next_row += 1
    data_first_row = header_row + 1
    for row_idx in range(data_first_row, ws.max_row + 1):
        for col_idx in range(1, len(headers) + 1):
            cell = ws.cell(row=row_idx, column=col_idx)
            if col_idx in money_cols:
                cell.number_format = "0.00"
            elif col_idx in qty_cols:
                cell.number_format = "0.####"
            elif col_idx in date_cols:
                cell.number_format = "yyyy-mm-dd"
            cell.alignment = Alignment(vertical="top", wrap_text=True)
    ws.freeze_panes = f"A{data_first_row}"
    ws.row_dimensions[header_row].height = 30
    for idx in range(1, len(headers) + 1):
        width = (widths or {}).get(idx)
        if width is None:
            max_len = len(str(headers[idx - 1]))
            for row_idx in range(data_first_row, min(ws.max_row, data_first_row + 198) + 1):
                val = ws.cell(row=row_idx, column=idx).value
                if val is not None:
                    max_len = max(max_len, len(str(val)))
            width = min(max(max_len + 2, 10), 46)
        ws.column_dimensions[get_column_letter(idx)].width = width


def _line_rows(entry: dict[str, Any]) -> list[dict[str, Any]]:
    # 经管理员复核通过的更正版本为有效口径；原单原值仍保存在 order_detail / 更正记录中。
    detail = entry.get("effective_order") or entry.get("order_detail") or {}
    reweigh_by_line = {
        item.get("line_no"): item
        for item in (entry.get("reweighs") or {}).get("items", [])
    }
    rows: list[dict[str, Any]] = []
    for index, item in enumerate(detail.get("items", []), start=1):
        raw_line_no = item.get("line_no")
        line_no = raw_line_no if isinstance(raw_line_no, int) and raw_line_no >= 1 else index
        rows.append(
            {
                "line_no": line_no,
                "line": item,
                "reweigh": reweigh_by_line.get(line_no, {}),
            }
        )
    return rows


def build_excel_workbook(report: dict[str, Any], info: dict[str, Any]) -> bytes:
    """生成真正的 .xlsx 工作簿，所有金额使用数值单元格并保留两位小数格式。"""
    wb = Workbook()

    # 1) 导出说明
    ws = wb.active
    ws.title = "导出说明"
    ws["A1"] = "食堂采购账目导出说明"
    ws["A1"].font = _TITLE_FONT
    ws.merge_cells("A1:B1")
    ws["A2"] = "导出编号/版本"
    ws["B2"] = info.get("version")
    ws["A3"] = "导出状态"
    ws["B3"] = info.get("mode_label")
    ws["A4"] = "导出时间（北京时间）"
    ws["B4"] = info.get("generated_at_beijing")
    ws["A5"] = "范围"
    ws["B5"] = info.get("scope_label")
    ws["A6"] = "日期范围"
    ws["B6"] = f"{info.get('start_date')} 至 {info.get('end_date')}（北京时间，含首尾）"
    row = 7
    for line in info.get("filters_text", []):
        ws.cell(row=row, column=1, value="筛选")
        ws.cell(row=row, column=2, value=line)
        row += 1
    closing = info.get("closing")
    if closing:
        ws.cell(row=row, column=1, value="封账信息")
        ws.cell(
            row=row,
            column=2,
            value=(
                f"封账版本 {closing.get('closing_id')} / 第 {closing.get('version')} 版；"
                f"封账时间 {closing.get('closed_at_beijing')}；封账人 {closing.get('closed_by')}；"
                f"备注 {closing.get('note') or '无'}；快照 SHA-256 {closing.get('snapshot_sha256')}"
            ),
        )
        row += 1
    ws.cell(row=row, column=1, value="口径说明")
    ws.cell(row=row, column=2, value="\n".join(info.get("basis_lines", [])))
    row += 1
    summary = report.get("summary", {})
    ws.cell(row=row, column=1, value="数据汇总")
    ws.cell(
        row=row,
        column=2,
        value=(
            f"单据 {summary.get('order_count', 0)} 张（有效 {summary.get('active_order_count', 0)}，"
            f"作废 {summary.get('voided_order_count', 0)}）；明细 {summary.get('line_count', 0)} 行；"
            f"照片 {summary.get('photo_count', 0)} 张；异常 {summary.get('anomaly_count', 0)} 条；"
            f"缺项 {summary.get('missing_count', 0)} 项；未结 {summary.get('unsettled_count', 0)} 单"
        ),
    )
    row += 1
    ws.cell(row=row, column=1, value="金额合计（有效单据）")
    ws.cell(
        row=row,
        column=2,
        value=(
            f"应计 {summary.get('subtotal_total', '0.00')}；实付 {summary.get('paid_total', '0.00')}；"
            f"累计退款 {summary.get('total_refund_total', '0.00')}；"
            f"累计报销 {summary.get('reimbursed_total', '0.00')}；"
            f"未报销 {summary.get('unreimbursed_total', '0.00')}"
        ),
    )
    row += 1
    ws.cell(row=row, column=1, value="作废单资金核查")
    ws.cell(
        row=row,
        column=2,
        value=(
            f"历史作废单仍有生效资金流水 {summary.get('voided_with_finance_order_count', 0)} 单；"
            f"退款 {summary.get('voided_with_finance_refund_total', '0.00')} 元；"
            f"报销 {summary.get('voided_with_finance_reimbursed_total', '0.00')} 元；"
            f"未报销 {summary.get('voided_with_finance_unreimbursed_total', '0.00')} 元"
            "（现行规则已禁止直接作废带有效退款/报销流水的单据，此类历史数据需管理员核查）"
        ),
    )
    row += 1
    ws.cell(row=row, column=1, value="缺项清单")
    missing_items = info.get("missing_items") or []
    ws.cell(row=row, column=2, value="\n".join(missing_items) if missing_items else "无")
    row += 1
    ws.cell(row=row, column=1, value="未结清单")
    unsettled = info.get("unsettled_orders") or []
    ws.cell(
        row=row,
        column=2,
        value=(
            "\n".join(
                f"{u['order_no']}：实付 {u['paid']} - 累计退款 {u['total_refund']} - 累计报销 {u['reimbursed']} = 未报销 {u['unreimbursed']}"
                for u in unsettled
            )
            if unsettled
            else "无"
        ),
    )
    ws.column_dimensions["A"].width = 24
    ws.column_dimensions["B"].width = 110
    for r in range(2, ws.max_row + 1):
        ws.cell(row=r, column=1).font = Font(bold=True)
        ws.cell(row=r, column=1).alignment = Alignment(vertical="top", wrap_text=True)
        ws.cell(row=r, column=2).alignment = Alignment(vertical="top", wrap_text=True)

    # 2) 明细（逐行，稳定明细编号）
    detail_rows: list[list[Any]] = []
    for entry in report.get("orders", []):
        for pair in _line_rows(entry):
            line_no = pair["line_no"]
            item = pair["line"]
            reweigh = pair["reweigh"]
            reweigh_history = reweigh.get("history") or []
            latest_reweigh = reweigh_history[-1] if reweigh_history else {}
            detail_rows.append(
                [
                    entry["order_no"],
                    f"{entry['order_no']}-L{line_no:02d}",
                    line_no,
                    entry.get("purchaser_display") or entry.get("purchaser") or "",
                    entry.get("source", ""),
                    _quoted_datetime(entry.get("purchased_at_beijing")),
                    item.get("name", ""),
                    _qty_number(item.get("qty")),
                    item.get("unit", ""),
                    _money_number(item.get("price")),
                    _money_number(item.get("subtotal")),
                    reweigh.get("current_version", 0),
                    _qty_number(reweigh.get("current_received")),
                    reweigh.get("current_received_unit") or "",
                    _qty_number(reweigh.get("received_in_purchase_unit")),
                    _qty_number(reweigh.get("difference")),
                    reweigh.get("difference_unit") or "",
                    reweigh.get("status_label") or "未复称",
                    _quoted_datetime(latest_reweigh.get("weighed_at") or latest_reweigh.get("weighed_at_beijing") or reweigh.get("current_weighed_at_beijing")),
                    "已作废" if entry.get("voided") else "有效",
                    "否" if entry.get("voided") else "是",
                ]
            )
    ws2 = wb.create_sheet("明细")
    _append_sheet(
        ws2,
        [
            "单据编号",
            "明细编号",
            "行号",
            "采购人",
            "来源",
            "采购时间(北京时间)",
            "品名",
            "采购数量",
            "单位",
            "单价",
            "小计",
            "最新复称版本",
            "最新复称数量",
            "最新复称单位",
            "折算采购单位数量",
            "差异",
            "差异单位",
            "数量核对状态",
            "最新复称时间",
            "单据状态",
            "计入汇总",
        ],
        detail_rows,
        money_cols={10, 11},
        qty_cols={8, 13, 15, 16},
        date_cols={6, 19},
        widths={1: 28, 2: 34, 5: 24, 7: 18, 18: 13, 20: 10},
    )

    # 3) 汇总（逐单 + 按来源）
    ws3 = wb.create_sheet("汇总")
    ws3["A1"] = "按单据汇总（有效单据金额；作废单仅列示不计入）"
    ws3["A1"].font = _TITLE_FONT
    summary_headers = [
        "单据编号",
        "采购人",
        "来源",
        "采购日期(北京时间)",
        "单据状态",
        "应计合计",
        "实付",
        "原单退款",
        "后续退款",
        "累计退款",
        "累计报销",
        "未报销余额",
        "结清状态",
        "计入汇总",
        "最新核对状态",
        "核对方式",
        "差额说明",
    ]
    summary_rows: list[list[Any]] = []
    for entry in report.get("orders", []):
        summary_rows.append(
            [
                entry["order_no"],
                entry.get("purchaser_display") or entry.get("purchaser") or "",
                entry.get("source", ""),
                _quoted_datetime(entry.get("purchased_at_beijing")),
                "已作废" if entry.get("voided") else "有效",
                _money_number(entry.get("subtotal_total")),
                _money_number(entry.get("paid")),
                _money_number(entry.get("order_refund")),
                _money_number(entry.get("subsequent_refund")),
                _money_number(entry.get("total_refund")),
                _money_number(entry.get("reimbursed")),
                _money_number(entry.get("unreimbursed")),
                "已结清" if entry.get("settled") else "未结清",
                "否" if entry.get("voided") else "是",
                entry.get("review_status_label", ""),
                entry.get("review_method_label", ""),
                (entry.get("effective_order") or entry.get("order_detail") or {}).get("difference_reason") or "",
            ]
        )
    _append_sheet(
        ws3,
        summary_headers,
        summary_rows,
        money_cols={6, 7, 8, 9, 10, 11, 12},
        date_cols={4},
        widths={1: 28, 3: 24, 15: 30, 16: 24, 17: 32},
    )
    total_row_idx = ws3.max_row + 1
    ws3.cell(row=total_row_idx, column=1, value="有效单据合计")
    for col_idx, summary_key in [
        (6, "subtotal_total"),
        (7, "paid_total"),
        (8, "order_refund_total"),
        (9, "subsequent_refund_total"),
        (10, "total_refund_total"),
        (11, "reimbursed_total"),
        (12, "unreimbursed_total"),
    ]:
        cell = ws3.cell(row=total_row_idx, column=col_idx, value=_money_number(summary.get(summary_key)))
        cell.number_format = "0.00"
    for col_idx in range(1, len(summary_headers) + 1):
        cell = ws3.cell(row=total_row_idx, column=col_idx)
        cell.font = Font(bold=True)
        cell.fill = _TOTAL_FILL
    # 按来源汇总
    source_row = total_row_idx + 3
    ws3.cell(row=source_row, column=1, value="按来源汇总（仅有效单据）").font = _TITLE_FONT
    source_headers = ["来源", "有效单数", "应计合计", "实付", "累计退款", "累计报销", "未报销余额"]
    for idx, header in enumerate(source_headers, start=1):
        ws3.cell(row=source_row + 1, column=idx, value=header)
    by_source: dict[str, list[dict[str, Any]]] = {}
    for entry in report.get("orders", []):
        if entry.get("voided"):
            continue
        by_source.setdefault(entry.get("source", ""), []).append(entry)
    for idx, (source_name, entries) in enumerate(sorted(by_source.items()), start=1):
        r = source_row + 1 + idx
        ws3.cell(row=r, column=1, value=source_name)
        ws3.cell(row=r, column=2, value=len(entries))
        for c, key in [
            (3, "subtotal_total"),
            (4, "paid"),
            (5, "total_refund"),
            (6, "reimbursed"),
            (7, "unreimbursed"),
        ]:
            total = sum((Decimal(e[key]) for e in entries), Decimal("0"))
            cell = ws3.cell(row=r, column=c, value=float(total.quantize(Decimal("0.01"))))
            cell.number_format = "0.00"

    # 4) 数量核对
    ws4 = wb.create_sheet("数量核对")
    qty_rows: list[list[Any]] = []
    for entry in report.get("orders", []):
        for pair in _line_rows(entry):
            line_no = pair["line_no"]
            item = pair["line"]
            rw = pair["reweigh"]
            history = rw.get("history", [])
            latest_event = history[-1] if history else {}
            reasons = [
                f"第{e.get('version')}版：{e.get('reason')}"
                for e in history
                if e.get("reason")
            ]
            qty_rows.append(
                [
                    entry["order_no"],
                    f"{entry['order_no']}-L{line_no:02d}",
                    line_no,
                    item.get("name", ""),
                    entry.get("source", ""),
                    _qty_number(item.get("qty")),
                    item.get("unit", ""),
                    _qty_number(item.get("received")),
                    item.get("received_unit") or "",
                    rw.get("current_version", 0),
                    _qty_number(rw.get("current_received")),
                    rw.get("current_received_unit") or "",
                    _qty_number(rw.get("received_in_purchase_unit")),
                    _qty_number(rw.get("difference")),
                    rw.get("difference_unit") or "",
                    rw.get("status_label") or "未申报复称",
                    rw.get("difference_reason") or "",
                    len(history),
                    "；".join(reasons),
                    "是" if rw.get("current_version", 0) == 0 else "否",
                    "是"
                    if rw.get("current_version", 0) > 0
                    and not any(
                        p.get("category") == "reweigh"
                        and p.get("reweigh_version") == rw.get("current_version")
                        and p.get("line_no") == line_no
                        for p in entry.get("photos", [])
                    )
                    else "否",
                    _quoted_datetime(latest_event.get("weighed_at_beijing") or latest_event.get("weighed_at")),
                ]
            )
    _append_sheet(
        ws4,
        [
            "单据编号",
            "明细编号",
            "行号",
            "品名",
            "来源",
            "采购数量",
            "采购单位",
            "原单申报复称",
            "原单复称单位",
            "最新复称版本",
            "最新复称数量",
            "最新复称单位",
            "折算采购单位数量",
            "差异",
            "差异单位",
            "数量核对状态",
            "差异说明",
            "历史版本数",
            "更正原因摘要",
            "是否漏称",
            "是否缺复称照",
            "最新复称时间",
        ],
        qty_rows,
        qty_cols={6, 8, 11, 13, 14},
        widths={1: 28, 2: 34, 4: 18, 5: 24, 17: 18, 19: 36, 22: 24},
    )

    # 5) 异常
    ws5 = wb.create_sheet("异常")
    anomaly_rows: list[list[Any]] = []
    for idx, anomaly in enumerate(report.get("anomalies", []), start=1):
        anomaly_rows.append(
            [
                f"AN-{idx:04d}",
                anomaly.get("priority"),
                anomaly.get("type"),
                anomaly.get("label"),
                anomaly.get("order_no") or "",
                anomaly.get("purchaser") or "",
                anomaly.get("source") or "",
                anomaly.get("detail") or "",
            ]
        )
    _append_sheet(
        ws5,
        ["异常编号", "优先级", "类型", "类型标签", "单据编号", "采购人", "来源", "说明"],
        anomaly_rows,
        widths={1: 12, 4: 24, 5: 28, 6: 14, 7: 24, 8: 70},
    )

    # 6) 垫付报销流水
    ws6 = wb.create_sheet("垫付报销")
    report_start = info.get("start_date")
    report_end = info.get("end_date")
    ledger_rows: list[list[Any]] = []
    for entry in report.get("orders", []):
        finance = entry.get("finance") or {}
        for item in finance.get("entries", []):
            category = item.get("entry_type_label") or item.get("entry_type")
            if item.get("entry_type") == "refund" and item.get("origin") == "order_original":
                category = "原单退款"
            elif item.get("entry_type") in {"refund", "reimbursement"} and item.get("origin") == "ledger":
                category = f"后续{item.get('entry_type_label', '')}"
            elif item.get("entry_type") == "legacy_reported_reimbursement":
                category = "旧单自报已报销（不计入余额）"
            date_in_period = bool(
                report_start and report_end and report_start <= item.get("entry_date", "") <= report_end
            )
            ledger_rows.append(
                [
                    item.get("entry_id", ""),
                    entry["order_no"],
                    entry.get("purchaser_display") or entry.get("purchaser") or "",
                    entry.get("source", ""),
                    category,
                    item.get("origin_label", ""),
                    _quoted_datetime(f"{item.get('entry_date', '1970-01-01')}T00:00:00+08:00"),
                    _money_number(item.get("amount")),
                    item.get("actor", ""),
                    item.get("basis", ""),
                    item.get("note", ""),
                    "是" if item.get("financial_effective") else "否（仅追溯）",
                    "是" if date_in_period else "跨期累计",
                    _money_number(finance.get("total_refund")),
                    _money_number(finance.get("reimbursed")),
                    _money_number(finance.get("unreimbursed")),
                    "已结清" if finance.get("settled") else "未结清",
                ]
            )
    for item in report.get("cross_week_entries", []):
        cross_entry_type = item.get("entry_type")
        if cross_entry_type == "refund":
            cross_category = "跨周退款"
        elif cross_entry_type == "reimbursement":
            cross_category = "跨周报销"
        else:
            cross_category = f"跨周{item.get('entry_type_label', '流水')}"
        ledger_rows.append(
            [
                item.get("entry_id", ""),
                item.get("order_no", ""),
                item.get("order_purchaser", ""),
                item.get("order_source", ""),
                cross_category,
                item.get("origin_label", ""),
                _quoted_datetime(f"{item.get('entry_date', '1970-01-01')}T00:00:00+08:00"),
                _money_number(item.get("amount")),
                item.get("actor", ""),
                item.get("basis", ""),
                item.get("note", ""),
                "是",
                "是（跨周）",
                _money_number(item.get("order_total_refund")),
                _money_number(item.get("order_reimbursed")),
                _money_number(item.get("order_unreimbursed_after")),
                "已结清" if item.get("order_settled_after") else "未结清",
            ]
        )
    _append_sheet(
        ws6,
        [
            "流水编号",
            "单据编号",
            "采购人",
            "来源",
            "流水类别",
            "流水来源",
            "日期(北京时间)",
            "金额",
            "经办",
            "依据",
            "备注",
            "财务有效",
            "计入期间",
            "该单累计退款",
            "该单累计报销",
            "该单未报销余额",
            "该单结清状态",
        ],
        ledger_rows,
        money_cols={8, 14, 15, 16},
        date_cols={7},
        widths={1: 32, 2: 28, 5: 24, 10: 32, 11: 30},
    )

    # 7) 更正记录：采购人更正申请与管理员复核/更正版本全留痕（只追加，不改原账）
    ws7 = wb.create_sheet("更正记录")
    correction_rows: list[list[Any]] = []
    for entry in report.get("orders", []):
        review = entry.get("review") or {}
        for event in review.get("review_history", []):
            action = event.get("action")
            if action not in {
                "purchaser_correction_request",
                "admin_correction",
                "admin_correction_reject",
            }:
                continue
            details = event.get("details") or {}
            changes = details.get("changes") if isinstance(details, dict) else {}
            summary_bits: list[str] = []
            if isinstance(changes, dict):
                for key, value in changes.items():
                    if key == "lines" and isinstance(value, list):
                        for change in value:
                            if not isinstance(change, dict):
                                continue
                            line_bits: list[str] = []
                            if "qty" in change:
                                line_bits.append(f"采购数量={change.get('qty')}")
                            if "price" in change:
                                line_bits.append(f"单价={change.get('price')} 元")
                            if line_bits:
                                summary_bits.append(f"第{change.get('line_no')}行 " + "、".join(line_bits))
                    elif key in {"merchant", "difference_reason", "payment_method", "receipt_status"}:
                        summary_bits.append(f"{key}={value}")
            diff = details.get("diff") if isinstance(details, dict) else None
            diff_bits: list[str] = []
            if isinstance(diff, list):
                for item in diff:
                    if not isinstance(item, dict):
                        continue
                    label = "采购数量" if item.get("field") == "qty" else "单价"
                    diff_bits.append(
                        f"第{item.get('line_no')}行{label} {item.get('before')} → {item.get('after')}"
                    )
            request_id = details.get("request_event_id") if isinstance(details, dict) else None
            correction_rows.append(
                [
                    entry["order_no"],
                    entry.get("purchaser_display") or entry.get("purchaser") or "",
                    event.get("version"),
                    event.get("action_label") or action,
                    "；".join(diff_bits or summary_bits) or "（申请内容见变更）",
                    event.get("reason") or "",
                    event.get("basis") or "",
                    event.get("actor") or "",
                    _quoted_datetime(event.get("created_at_beijing") or event.get("created_at")),
                    (
                        "已作废不计入汇总"
                        if entry.get("voided")
                        else f"有效应计 {entry.get('subtotal_total')} 元（原单 {entry.get('original_subtotal_total') or (entry.get('order_detail') or {}).get('subtotal_total')} 元）"
                    ),
                    request_id or "",
                ]
            )
    _append_sheet(
        ws7,
        [
            "单据编号",
            "采购人",
            "事件版本",
            "动作",
            "变更摘要",
            "原因",
            "依据",
            "经办",
            "时间(北京时间)",
            "金额口径",
            "关联申请编号",
        ],
        correction_rows,
        date_cols={9},
        widths={1: 28, 4: 26, 5: 40, 6: 36, 7: 32, 8: 14, 10: 34, 11: 32},
    )

    buffer = io.BytesIO()
    # 固定工作簿属性与 ZIP 条目时间，保证同一封账版重复导出字节一致。
    generated_text = str(info.get("generated_at") or "")
    try:
        generated_dt = datetime.fromisoformat(generated_text.replace("Z", "+00:00"))
    except ValueError:
        generated_dt = datetime.now(timezone.utc)
    wb.properties.created = generated_dt.replace(tzinfo=None)
    wb.properties.modified = generated_dt.replace(tzinfo=None)
    wb.properties.creator = "食堂采购管理系统"
    wb.properties.lastModifiedBy = "食堂采购管理系统"
    wb.save(buffer)
    if generated_dt.tzinfo is not None:
        fixed_modified = generated_dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    else:
        fixed_modified = generated_dt.strftime("%Y-%m-%dT%H:%M:%SZ")
    return _normalize_zip_bytes(buffer.getvalue(), fixed_modified)


def _normalize_zip_bytes(raw: bytes, modified_text: str | None = None) -> bytes:
    """把 xlsx 内部 ZIP 条目时间与核心属性时间归一化，避免同一快照两次导出字节不同。"""
    source_buffer = io.BytesIO(raw)
    output = io.BytesIO()
    with zipfile.ZipFile(source_buffer, "r") as src, zipfile.ZipFile(
        output, "w", compression=zipfile.ZIP_DEFLATED, allowZip64=True
    ) as dst:
        for entry in src.infolist():
            data = src.read(entry.filename)
            if entry.filename == "docProps/core.xml" and modified_text:
                text = data.decode("utf-8")
                text = re.sub(
                    r"(<dcterms:modified[^>]*>)[^<]*(</dcterms:modified>)",
                    lambda m: m.group(1) + modified_text + m.group(2),
                    text,
                )
                data = text.encode("utf-8")
            fixed = zipfile.ZipInfo(entry.filename, date_time=(1980, 1, 1, 0, 0, 0))
            fixed.compress_type = zipfile.ZIP_DEFLATED
            fixed.external_attr = entry.external_attr
            dst.writestr(fixed, data)
    return output.getvalue()


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def build_photos_zip(
    report: dict[str, Any],
    info: dict[str, Any],
    evidence: Any,
) -> tuple[bytes, dict[str, Any]]:
    """按采购日期（北京时间）归月/自然周/日/单号打包照片，并输出 manifest 与索引。"""
    buffer = io.BytesIO()
    manifest: dict[str, Any] = {
        "schema_version": "stage3-photos-zip-v1",
        "export_version": info.get("version"),
        "export_mode": info.get("mode"),
        "export_mode_label": info.get("mode_label"),
        "scope_label": info.get("scope_label"),
        "start_date": info.get("start_date"),
        "end_date": info.get("end_date"),
        "generated_at": info.get("generated_at"),
        "archive_layout": "照片/<月份YYYY-MM>/<自然周YYYY-Www>/<采购日YYYY-MM-DD>/<单据编号>/<photo_id>__<类别>__<关联行或订单>__v<复称版本>__<original|watermarked>.<扩展名>",
        "files": [],
        "missing_files": [],
        "counts": {"photos": 0, "files": 0, "orders": 0, "months": {}, "missing_files": 0},
    }
    index_rows: list[dict[str, Any]] = []
    seen_photo_ids: set[str] = set()
    month_counts: dict[str, int] = {}

    with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED, allowZip64=True) as archive:
        for entry in report.get("orders", []):
            order_no = entry["order_no"]
            manifest["counts"]["orders"] += 1
            photos = entry.get("photos", [])
            if not photos:
                # 空照片短路：无照片单据不做日期归档键计算与证据库文件查找。
                continue
            purchase_date_text = entry.get("purchase_date_beijing")
            if not purchase_date_text:
                purchase_date_text = str(entry.get("purchased_at_beijing", ""))[:10]
            purchase_date = date.fromisoformat(purchase_date_text)
            iso = purchase_date.isocalendar()
            month_key = purchase_date.strftime("%Y-%m")
            week_key = f"{iso.year}-W{iso.week:02d}"
            day_key = purchase_date.isoformat()
            for photo in photos:
                photo_id = photo.get("photo_id")
                if not photo_id or photo_id in seen_photo_ids:
                    continue
                seen_photo_ids.add(photo_id)
                manifest["counts"]["photos"] += 1
                month_counts[month_key] = month_counts.get(month_key, 0) + 1
                line_no = photo.get("line_no")
                reweigh_version = photo.get("reweigh_version")
                scope_part = f"line-{line_no}" if line_no is not None else "order"
                version_part = f"v{int(reweigh_version)}" if reweigh_version is not None else "v0"
                schema_version = str(photo.get("schema_version") or "r9-dual")
                category = str(photo.get("category") or photo.get("photo_role") or "unknown")
                base_name = f"{photo_id}__{category}__{scope_part}__{version_part}"
                folder = f"照片/{month_key}/{week_key}/{day_key}/{order_no}"
                file_record: dict[str, Any] = {
                    "photo_id": photo_id,
                    "order_no": order_no,
                    "line_no": line_no,
                    "reweigh_version": reweigh_version,
                    "category": category,
                    "schema_version": schema_version,
                    "photo_role": photo.get("photo_role"),
                    "source": photo.get("source"),
                    "uploaded_by": photo.get("uploaded_by"),
                    "taken_at": photo.get("taken_at") or photo.get("captured_at"),
                    "captured_at": photo.get("captured_at"),
                    "server_received_at": photo.get("server_received_at"),
                    "purchase_date_beijing": day_key,
                    "month": month_key,
                    "week": week_key,
                    "day": day_key,
                    "original_path": None,
                    "original_sha256": photo.get("original_sha256"),
                    "original_size": photo.get("original_size"),
                    "watermarked_path": None,
                    "watermarked_sha256": photo.get("watermarked_sha256"),
                    "watermarked_size": photo.get("watermarked_size"),
                    "final_path": None,
                    "final_sha256": photo.get("sha256"),
                    "final_size": photo.get("size_bytes"),
                }

                def _write_variant(variant: str, expected_sha: Any, expected_size: Any,
                                   final: bool = False) -> None:
                    if final:
                        found = evidence.file_for_final(photo_id)
                    else:
                        found = evidence.file_for(photo_id, variant)
                    if found is None:
                        manifest["missing_files"].append(
                            {"photo_id": photo_id, "order_no": order_no, "variant": variant,
                             "reason": "证据库无此照片记录"}
                        )
                        return
                    path, stored_name, _content_type = found
                    suffix = Path(stored_name).suffix or ".jpg"
                    archive_path = f"{folder}/{base_name}__{variant}{suffix}"
                    if not path.is_file():
                        manifest["missing_files"].append(
                            {"photo_id": photo_id, "order_no": order_no, "variant": variant,
                             "reason": f"照片文件不存在：{archive_path}"}
                        )
                        return
                    data = path.read_bytes()
                    actual_sha = _sha256_bytes(data)
                    if expected_sha and actual_sha != expected_sha:
                        manifest["missing_files"].append(
                            {"photo_id": photo_id, "order_no": order_no, "variant": variant,
                             "reason": "照片文件 SHA-256 与归档记录不一致",
                             "expected_sha256": expected_sha, "actual_sha256": actual_sha}
                        )
                        return
                    if expected_size is not None and len(data) != expected_size:
                        manifest["missing_files"].append(
                            {"photo_id": photo_id, "order_no": order_no, "variant": variant,
                             "reason": "照片文件大小与归档记录不一致"}
                        )
                        return
                    info_zip = zipfile.ZipInfo(
                        archive_path,
                        date_time=(purchase_date.year, purchase_date.month, purchase_date.day, 0, 0, 0),
                    )
                    info_zip.compress_type = zipfile.ZIP_DEFLATED
                    archive.writestr(info_zip, data)
                    manifest["counts"]["files"] += 1
                    if final:
                        file_record["final_path"] = archive_path
                        file_record["final_sha256"] = actual_sha
                        file_record["final_size"] = len(data)
                    else:
                        file_record[f"{variant}_path"] = archive_path
                        file_record[f"{variant}_sha256"] = actual_sha
                        file_record[f"{variant}_size"] = len(data)

                if schema_version == "r9-single-v1":
                    # v1 只取最终成品一份；旧双图历史数据仍按原 original/watermarked 两份导出。
                    _write_variant("final", photo.get("sha256"), photo.get("size_bytes"), final=True)
                else:
                    for variant, expected_sha, expected_size in [
                        ("original", photo.get("original_sha256"), photo.get("original_size")),
                        ("watermarked", photo.get("watermarked_sha256"), photo.get("watermarked_size")),
                    ]:
                        _write_variant(variant, expected_sha, expected_size)
                manifest["files"].append(file_record)
                index_rows.append(
                    {
                        "photo_id": photo_id,
                        "order_no": order_no,
                        "line_no": "" if line_no is None else line_no,
                        "reweigh_version": "" if reweigh_version is None else reweigh_version,
                        "category": category,
                        "schema_version": schema_version,
                        "photo_role": photo.get("photo_role") or "",
                        "source": photo.get("source") or "",
                        "taken_at": photo.get("taken_at") or photo.get("captured_at") or "",
                        "captured_at": photo.get("captured_at") or "",
                        "server_received_at": photo.get("server_received_at") or "",
                        "purchase_date_beijing": day_key,
                        "month": month_key,
                        "week": week_key,
                        "day": day_key,
                        "original_path": file_record.get("original_path") or "",
                        "original_sha256": file_record.get("original_sha256") or "",
                        "watermarked_path": file_record.get("watermarked_path") or "",
                        "watermarked_sha256": file_record.get("watermarked_sha256") or "",
                        "final_path": file_record.get("final_path") or "",
                        "final_sha256": file_record.get("final_sha256") or "",
                    }
                )
        manifest["counts"]["months"] = dict(sorted(month_counts.items()))
        manifest["counts"]["missing_files"] = len(manifest["missing_files"])
        manifest_bytes = json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True).encode("utf-8")
        fixed_manifest = zipfile.ZipInfo("manifest.json", date_time=(1980, 1, 1, 0, 0, 0))
        fixed_manifest.compress_type = zipfile.ZIP_DEFLATED
        archive.writestr(fixed_manifest, manifest_bytes)
        csv_buffer = io.StringIO()
        fieldnames = [
            "photo_id",
            "order_no",
            "line_no",
            "reweigh_version",
            "category",
            "schema_version",
            "photo_role",
            "source",
            "taken_at",
            "captured_at",
            "server_received_at",
            "purchase_date_beijing",
            "month",
            "week",
            "day",
            "original_path",
            "original_sha256",
            "watermarked_path",
            "watermarked_sha256",
            "final_path",
            "final_sha256",
        ]
        writer = csv.DictWriter(csv_buffer, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(index_rows)
        fixed_csv = zipfile.ZipInfo("照片索引.csv", date_time=(1980, 1, 1, 0, 0, 0))
        fixed_csv.compress_type = zipfile.ZIP_DEFLATED
        archive.writestr(fixed_csv, ("\ufeff" + csv_buffer.getvalue()).encode("utf-8"))
    return buffer.getvalue(), manifest["counts"] | {"missing_files_detail": manifest["missing_files"]}