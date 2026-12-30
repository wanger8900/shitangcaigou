"""purchase.py 的单元测试（仅使用 Python 标准库）。

在项目目录运行：
    python -m unittest -v test_purchase.py
"""

import copy
import json
import unittest
from decimal import Decimal, localcontext

from purchase import (
    PurchaseValidationError,
    STATUS_INCOMPARABLE_UNIT,
    STATUS_LABELS,
    STATUS_MATCHED,
    STATUS_NOT_REWEIGHED,
    STATUS_OVER,
    STATUS_SHORT,
    calculate,
)


def beef_item(**overrides):
    """任务书中的牛肉采购项，可按测试需要覆盖字段。"""
    item = {
        "name": "牛肉",
        "qty": "20",
        "unit": "斤",
        "price": "28",
        "received": "9.5",
        "received_unit": "公斤",
    }
    item.update(overrides)
    return item


class SampleAndStatusTests(unittest.TestCase):
    def test_required_beef_sample(self):
        result = calculate(
            [beef_item()],
            paid="560",
            refund="28",
            reimbursed="500",
        )

        item = result["items"][0]
        self.assertEqual(item["name"], "牛肉")
        self.assertEqual(item["qty"], "20")
        self.assertEqual(item["unit"], "斤")
        self.assertEqual(item["price"], "28")
        self.assertEqual(item["received"], "9.5")
        self.assertEqual(item["received_unit"], "公斤")
        self.assertEqual(item["subtotal"], "560.00")
        self.assertEqual(item["received_in_purchase_unit"], "19")
        self.assertEqual(item["difference"], "-1")
        self.assertEqual(item["difference_unit"], "斤")
        self.assertEqual(item["status"], STATUS_SHORT)
        self.assertEqual(item["status_label"], "短收")
        self.assertIsNone(item["difference_reason"])

        self.assertEqual(result["subtotal_total"], "560.00")
        self.assertEqual(result["paid"], "560.00")
        self.assertEqual(result["refund"], "28.00")
        self.assertEqual(result["reimbursed"], "500.00")
        self.assertEqual(result["unreimbursed"], "32.00")
        self.assertEqual(result["warnings"], [])

        encoded = json.dumps(result, ensure_ascii=False)
        self.assertEqual(json.loads(encoded), result)
        self.assertIn("短收", encoded)

    def test_five_statuses_are_distinct_in_one_order(self):
        items = [
            {
                "name": "猪肉",
                "qty": "10",
                "unit": "斤",
                "price": "15",
                "received": "5",
                "received_unit": "公斤",
            },
            {
                "name": "牛肉",
                "qty": "20",
                "unit": "斤",
                "price": "28",
                "received": "9.5",
                "received_unit": "公斤",
            },
            {
                "name": "鸡蛋",
                "qty": "5",
                "unit": "公斤",
                "price": "10",
                "received": "12000",
                "received_unit": "克",
            },
            {
                "name": "青菜",
                "qty": "3",
                "unit": "斤",
                "price": "4",
            },
            {
                "name": "桶装油",
                "qty": "2",
                "unit": "桶",
                "price": "60",
                "received": "2",
                "received_unit": "件",
            },
        ]

        result = calculate(items, paid="900", refund="0", reimbursed="800")
        result_items = result["items"]

        self.assertEqual(
            [item["status"] for item in result_items],
            [
                STATUS_MATCHED,
                STATUS_SHORT,
                STATUS_OVER,
                STATUS_NOT_REWEIGHED,
                STATUS_INCOMPARABLE_UNIT,
            ],
        )
        self.assertEqual(
            [item["status_label"] for item in result_items],
            ["数量一致", "短收", "多收", "未复称", "单位不可比较"],
        )
        self.assertEqual(
            [item["difference"] for item in result_items],
            ["0", "-1", "7", None, None],
        )
        self.assertEqual(
            [item["difference_reason"] for item in result_items],
            [None, None, None, "未复称", "单位不可比较"],
        )
        self.assertEqual(len(set(STATUS_LABELS.values())), 5)

        self.assertEqual(
            [item["subtotal"] for item in result_items],
            ["150.00", "560.00", "50.00", "12.00", "120.00"],
        )
        self.assertEqual(result["subtotal_total"], "892.00")
        self.assertEqual(result["paid"], "900.00")
        self.assertEqual(result["refund"], "0.00")
        self.assertEqual(result["reimbursed"], "800.00")
        self.assertEqual(result["unreimbursed"], "100.00")
        self.assertEqual(result["warnings"], [])

    def test_weight_conversions_and_aliases(self):
        items = [
            {
                "name": "整公斤",
                "qty": "1",
                "unit": "公斤",
                "price": "1",
                "received": "1000",
                "received_unit": "克",
            },
            {
                "name": "整克",
                "qty": "500",
                "unit": "克",
                "price": "0.02",
                "received": "0.5",
                "received_unit": "公斤",
            },
            {
                "name": "克换斤",
                "qty": "2",
                "unit": "斤",
                "price": "3.5",
                "received": "1200",
                "received_unit": "克",
            },
            {
                "name": "斤换公斤",
                "qty": "1",
                "unit": "公斤",
                "price": "8",
                "received": "1.5",
                "received_unit": "斤",
            },
            {
                "name": "千克与市斤",
                "qty": "2",
                "unit": "千克",
                "price": "4.5",
                "received": "3",
                "received_unit": "市斤",
            },
            {
                "name": "英文别名",
                "qty": "250",
                "unit": "g",
                "price": "0.04",
                "received": "0.25",
                "received_unit": "kg",
            },
        ]

        result = calculate(items, paid="45", reimbursed="45")
        result_items = result["items"]

        self.assertEqual(
            [item["received_in_purchase_unit"] for item in result_items],
            ["1", "500", "2.4", "0.75", "1.5", "250"],
        )
        self.assertEqual(
            [item["difference"] for item in result_items],
            ["0", "0", "0.4", "-0.25", "-0.5", "0"],
        )
        self.assertEqual(
            [item["difference_unit"] for item in result_items],
            ["公斤", "克", "斤", "公斤", "千克", "g"],
        )
        self.assertEqual(
            [item["status"] for item in result_items],
            [
                STATUS_MATCHED,
                STATUS_MATCHED,
                STATUS_OVER,
                STATUS_SHORT,
                STATUS_SHORT,
                STATUS_MATCHED,
            ],
        )
        self.assertEqual(
            [item["subtotal"] for item in result_items],
            ["1.00", "10.00", "7.00", "8.00", "9.00", "10.00"],
        )
        self.assertEqual(result["subtotal_total"], "45.00")
        self.assertEqual(result["paid"], "45.00")
        self.assertEqual(result["unreimbursed"], "0.00")

    def test_non_weight_units_only_compare_when_same(self):
        items = [
            {
                "name": "一致件",
                "qty": "4",
                "unit": "件",
                "price": "2.5",
                "received": "4",
                "received_unit": "件",
            },
            {
                "name": "短收袋",
                "qty": "3",
                "unit": "袋",
                "price": "1.2",
                "received": "2.5",
                "received_unit": "袋",
            },
            {
                "name": "多收桶",
                "qty": "2",
                "unit": "桶",
                "price": "30",
                "received": "3",
                "received_unit": "桶",
            },
            {
                "name": "件对袋",
                "qty": "4",
                "unit": "件",
                "price": "2.5",
                "received": "4",
                "received_unit": "袋",
            },
            {
                "name": "重量对件",
                "qty": "2",
                "unit": "公斤",
                "price": "5",
                "received": "2",
                "received_unit": "件",
            },
            {
                "name": "件对克",
                "qty": "2",
                "unit": "件",
                "price": "5",
                "received": "1000",
                "received_unit": "克",
            },
        ]

        result = calculate(items, paid="103.6")
        result_items = result["items"]

        self.assertEqual(
            [item["status"] for item in result_items],
            [
                STATUS_MATCHED,
                STATUS_SHORT,
                STATUS_OVER,
                STATUS_INCOMPARABLE_UNIT,
                STATUS_INCOMPARABLE_UNIT,
                STATUS_INCOMPARABLE_UNIT,
            ],
        )
        self.assertEqual(
            [item["difference"] for item in result_items],
            ["0", "-0.5", "1", None, None, None],
        )
        for item in result_items[:3]:
            self.assertIsNone(item["difference_reason"])
            self.assertEqual(item["difference_unit"], item["unit"])

        for item in result_items[3:]:
            self.assertEqual(item["status_label"], "单位不可比较")
            self.assertEqual(item["difference_reason"], "单位不可比较")
            self.assertIsNone(item["difference_unit"])
            self.assertIsNone(item["received_in_purchase_unit"])
            self.assertEqual(item["received"], item["received"])
            self.assertIsNotNone(item["received_unit"])

        self.assertEqual(result_items[3]["received"], "4")
        self.assertEqual(result_items[3]["received_unit"], "袋")
        self.assertEqual(result["subtotal_total"], "103.60")
        self.assertEqual(result["paid"], "103.60")

    def test_not_reweighed_variants_are_null_not_zero_received(self):
        missing_keys = beef_item()
        missing_keys.pop("received")
        missing_keys.pop("received_unit")

        variants = [
            ("missing", missing_keys),
            ("none", beef_item(received=None, received_unit=None)),
            ("blank", beef_item(received="", received_unit="")),
            ("spaces", beef_item(received="   ", received_unit="公斤")),
        ]

        for label, item in variants:
            with self.subTest(case=label):
                result = calculate([item], paid="560")
                result_item = result["items"][0]

                self.assertEqual(result_item["status"], STATUS_NOT_REWEIGHED)
                self.assertEqual(result_item["status_label"], "未复称")
                self.assertEqual(result_item["difference_reason"], "未复称")
                self.assertIsNone(result_item["difference"])
                self.assertIsNone(result_item["difference_unit"])
                self.assertIsNone(result_item["received"])
                self.assertIsNone(result_item["received_unit"])
                self.assertIsNone(result_item["received_in_purchase_unit"])
                self.assertEqual(result_item["subtotal"], "560.00")
                self.assertEqual(result["subtotal_total"], "560.00")
                self.assertEqual(result["paid"], "560.00")

    def test_zero_received_is_valid_short_receipt(self):
        item = {
            "name": "零实收",
            "qty": "1",
            "unit": "斤",
            "price": "5",
            "received": "0",
            "received_unit": "克",
        }
        result = calculate([item], paid="5")
        result_item = result["items"][0]

        self.assertEqual(result_item["received"], "0")
        self.assertEqual(result_item["received_unit"], "克")
        self.assertEqual(result_item["received_in_purchase_unit"], "0")
        self.assertEqual(result_item["difference"], "-1")
        self.assertEqual(result_item["status"], STATUS_SHORT)
        self.assertEqual(result_item["status_label"], "短收")
        self.assertIsNone(result_item["difference_reason"])
        self.assertEqual(result_item["subtotal"], "5.00")
        self.assertEqual(result["paid"], "5.00")

    def test_reweigh_difference_does_not_change_paid_or_subtotal(self):
        short_result = calculate([beef_item()], paid="500")
        over_result = calculate(
            [beef_item(received="22", received_unit="斤")],
            paid="500",
        )

        self.assertEqual(short_result["items"][0]["difference"], "-1")
        self.assertEqual(over_result["items"][0]["difference"], "2")
        self.assertEqual(short_result["items"][0]["subtotal"], "560.00")
        self.assertEqual(over_result["items"][0]["subtotal"], "560.00")
        self.assertEqual(short_result["subtotal_total"], "560.00")
        self.assertEqual(over_result["subtotal_total"], "560.00")
        self.assertEqual(short_result["paid"], "500.00")
        self.assertEqual(over_result["paid"], "500.00")
        self.assertEqual(short_result["unreimbursed"], "500.00")
        self.assertEqual(over_result["unreimbursed"], "500.00")


class MoneyRoundingAndBalanceTests(unittest.TestCase):
    def test_two_half_cent_items_round_each_then_sum(self):
        items = [
            {
                "name": "物品甲",
                "qty": "1",
                "unit": "件",
                "price": "0.005",
                "received": "1",
                "received_unit": "件",
            },
            {
                "name": "物品乙",
                "qty": "1",
                "unit": "件",
                "price": "0.005",
                "received": "1",
                "received_unit": "件",
            },
        ]

        result = calculate(items, paid="0.02", reimbursed="0.02")

        self.assertEqual(
            [item["subtotal"] for item in result["items"]],
            ["0.01", "0.01"],
        )
        self.assertEqual(result["subtotal_total"], "0.02")
        self.assertEqual(result["paid"], "0.02")
        self.assertEqual(result["reimbursed"], "0.02")
        self.assertEqual(result["unreimbursed"], "0.00")
        self.assertEqual(result["warnings"], [])

    def test_half_up_rounding_not_bankers_rounding(self):
        prices = ["2.675", "1.005", "0.004", "0.005"]
        expected = ["2.68", "1.01", "0.00", "0.01"]
        items = [
            {"name": f"测试{i}", "qty": "1", "unit": "件", "price": price}
            for i, price in enumerate(prices, start=1)
        ]

        result = calculate(items, paid="3.70", reimbursed="3.70")

        self.assertEqual(
            [item["subtotal"] for item in result["items"]],
            expected,
        )
        self.assertEqual(result["subtotal_total"], "3.70")
        self.assertEqual(result["paid"], "3.70")
        self.assertEqual(result["reimbursed"], "3.70")
        self.assertEqual(result["unreimbursed"], "0.00")

    def test_whole_order_amounts_round_half_up_and_balance_uses_rounded_values(self):
        item = {
            "name": "测试品",
            "qty": "1",
            "unit": "份",
            "price": "0.005",
            "received": "1",
            "received_unit": "份",
        }

        result = calculate(
            [item],
            paid="1.005",
            refund="0.004",
            reimbursed="0.004",
        )

        self.assertEqual(result["items"][0]["subtotal"], "0.01")
        self.assertEqual(result["subtotal_total"], "0.01")
        self.assertEqual(result["paid"], "1.01")
        self.assertEqual(result["refund"], "0.00")
        self.assertEqual(result["reimbursed"], "0.00")
        # 用已保留两位小数的整单金额计算：1.01 - 0.00 - 0.00 = 1.01。
        self.assertEqual(result["unreimbursed"], "1.01")
        self.assertEqual(result["warnings"], [])

    def test_negative_balance_and_exact_zero_balance(self):
        cases = [
            (
                {"paid": "100.00", "refund": "20.00", "reimbursed": "90.00"},
                "-10.00",
                True,
            ),
            (
                {"paid": "50", "refund": "60", "reimbursed": "0"},
                "-10.00",
                True,
            ),
            (
                {"paid": "10.00", "refund": "0", "reimbursed": "10.00"},
                "0.00",
                False,
            ),
        ]

        for amounts, expected_balance, should_warn in cases:
            with self.subTest(amounts=amounts):
                result = calculate([beef_item()], **amounts)
                self.assertEqual(result["unreimbursed"], expected_balance)

                if should_warn:
                    self.assertEqual(len(result["warnings"]), 1)
                    self.assertIn("未报销余额为负", result["warnings"][0])
                    self.assertIn(expected_balance, result["warnings"][0])
                else:
                    self.assertEqual(result["warnings"], [])

                json.dumps(result, ensure_ascii=False)

    def test_zero_amounts_and_zero_price_are_valid(self):
        item = {
            "name": "赠品",
            "qty": "2",
            "unit": "件",
            "price": "0",
            "received": "2",
            "received_unit": "件",
        }

        result = calculate([item], paid="0")

        self.assertEqual(result["items"][0]["subtotal"], "0.00")
        self.assertEqual(result["items"][0]["status"], STATUS_MATCHED)
        self.assertEqual(result["subtotal_total"], "0.00")
        self.assertEqual(result["paid"], "0.00")
        self.assertEqual(result["refund"], "0.00")
        self.assertEqual(result["reimbursed"], "0.00")
        self.assertEqual(result["unreimbursed"], "0.00")
        self.assertEqual(result["warnings"], [])

    def test_negative_zero_inputs_are_normalized(self):
        item = {
            "name": "负零测试",
            "qty": "1",
            "unit": "斤",
            "price": "-0",
            "received": "-0.00",
            "received_unit": "斤",
        }

        result = calculate(
            [item],
            paid="-0",
            refund="-0.00",
            reimbursed="-0",
        )

        result_item = result["items"][0]
        self.assertEqual(result_item["price"], "0")
        self.assertEqual(result_item["received"], "0")
        self.assertEqual(result_item["difference"], "-1")
        self.assertEqual(result_item["status"], STATUS_SHORT)
        self.assertEqual(result_item["subtotal"], "0.00")
        self.assertEqual(result["subtotal_total"], "0.00")
        self.assertEqual(result["paid"], "0.00")
        self.assertEqual(result["refund"], "0.00")
        self.assertEqual(result["reimbursed"], "0.00")
        self.assertEqual(result["unreimbursed"], "0.00")
        self.assertEqual(result["warnings"], [])
        self.assertNotIn("-0.00", json.dumps(result, ensure_ascii=False))

    def test_order_level_money_is_counted_once_not_per_item(self):
        items = [
            {"name": "甲", "qty": "1", "unit": "件", "price": "10"},
            {"name": "乙", "qty": "1", "unit": "件", "price": "20"},
            {"name": "丙", "qty": "1", "unit": "件", "price": "30"},
        ]

        result = calculate(
            items,
            paid="100",
            refund="10",
            reimbursed="40",
        )

        self.assertEqual(result["subtotal_total"], "60.00")
        self.assertEqual(result["paid"], "100.00")
        self.assertEqual(result["refund"], "10.00")
        self.assertEqual(result["reimbursed"], "40.00")
        self.assertEqual(result["unreimbursed"], "50.00")
        self.assertEqual(result["warnings"], [])

    def test_paid_is_preserved_even_when_it_differs_from_subtotal_total(self):
        item = {"name": "议价品", "qty": "2", "unit": "件", "price": "12.5"}

        result = calculate([item], paid="30")

        self.assertEqual(result["subtotal_total"], "25.00")
        self.assertEqual(result["paid"], "30.00")
        self.assertEqual(result["unreimbursed"], "30.00")
        self.assertEqual(result["warnings"], [])


class PrecisionFormattingAndInputTests(unittest.TestCase):
    def test_exact_decimal_arithmetic_beyond_default_context_precision(self):
        huge_qty = "1" + "0" * 30  # 10^30
        huge_base = "1005" + "0" * 27  # 10^30 * 1.005
        items = [
            {
                "name": "大额测试",
                "qty": huge_qty,
                "unit": "斤",
                "price": "1.005",
                "received": huge_qty,
                "received_unit": "斤",
            },
            {
                "name": "小额测试",
                "qty": "0.01",
                "unit": "斤",
                "price": "0.5",
                "received": "0.01",
                "received_unit": "斤",
            },
        ]

        result = calculate(
            items,
            paid=huge_base + ".25",
            refund="0.05",
            reimbursed=huge_base + ".00",
        )

        self.assertEqual(result["items"][0]["subtotal"], huge_base + ".00")
        self.assertEqual(result["items"][0]["difference"], "0")
        self.assertEqual(result["items"][1]["subtotal"], "0.01")
        self.assertEqual(result["subtotal_total"], huge_base + ".01")
        self.assertEqual(result["paid"], huge_base + ".25")
        self.assertEqual(result["refund"], "0.05")
        self.assertEqual(result["reimbursed"], huge_base + ".00")
        self.assertEqual(result["unreimbursed"], "0.20")
        self.assertEqual(result["warnings"], [])

    def test_decimal_fractions_have_no_binary_float_artifacts(self):
        items = [
            {"name": "甲", "qty": "1", "unit": "件", "price": "0.1"},
            {"name": "乙", "qty": "1", "unit": "件", "price": "0.2"},
        ]

        result = calculate(items, paid="0.3", reimbursed="0.3")

        self.assertEqual(result["items"][0]["subtotal"], "0.10")
        self.assertEqual(result["items"][1]["subtotal"], "0.20")
        self.assertEqual(result["subtotal_total"], "0.30")
        self.assertEqual(result["unreimbursed"], "0.00")

    def test_whitespace_and_plus_signs_are_canonicalized(self):
        item = {
            "name": " 牛肉 ",
            "qty": " +20.00 ",
            "unit": " 斤 ",
            "price": " +28.000 ",
            "received": " +9.50 ",
            "received_unit": " 公斤 ",
        }

        result = calculate(
            [item],
            paid=" 560.00 ",
            refund=" +28 ",
            reimbursed=" 500.0 ",
        )

        result_item = result["items"][0]
        self.assertEqual(result_item["name"], "牛肉")
        self.assertEqual(result_item["qty"], "20")
        self.assertEqual(result_item["unit"], "斤")
        self.assertEqual(result_item["price"], "28")
        self.assertEqual(result_item["received"], "9.5")
        self.assertEqual(result_item["received_unit"], "公斤")
        self.assertEqual(result_item["received_in_purchase_unit"], "19")
        self.assertEqual(result_item["subtotal"], "560.00")
        self.assertEqual(result_item["difference"], "-1")
        self.assertEqual(result["subtotal_total"], "560.00")
        self.assertEqual(result["paid"], "560.00")
        self.assertEqual(result["refund"], "28.00")
        self.assertEqual(result["reimbursed"], "500.00")
        self.assertEqual(result["unreimbursed"], "32.00")

    def test_inputs_are_not_mutated_extra_fields_ignored_and_tuple_accepted(self):
        item = beef_item(note="额外字段")
        snapshot = copy.deepcopy(item)

        result_from_list = calculate([item], paid="560", refund="28", reimbursed="500")
        result_from_tuple = calculate(
            (beef_item(),), paid="560", refund="28", reimbursed="500"
        )

        self.assertEqual(item, snapshot)
        self.assertEqual(result_from_list, result_from_tuple)
        self.assertNotIn("note", result_from_list["items"][0])

    def test_result_is_directly_json_serializable_without_decimal_objects(self):
        result = calculate([beef_item()], paid="560", refund="28", reimbursed="500")
        encoded = json.dumps(result, ensure_ascii=False)
        decoded = json.loads(encoded)

        self.assertEqual(decoded, result)
        self.assertIsInstance(result["items"][0]["subtotal"], str)
        self.assertIsInstance(result["items"][0]["difference"], str)
        self.assertIsInstance(result["paid"], str)
        self.assertIsInstance(result["unreimbursed"], str)

        def assert_no_decimal(value):
            self.assertNotIsInstance(value, Decimal)
            if isinstance(value, dict):
                for child in value.values():
                    assert_no_decimal(child)
            elif isinstance(value, list):
                for child in value:
                    assert_no_decimal(child)

        assert_no_decimal(result)


class SubtractionPrecisionRegressionTests(unittest.TestCase):
    LONG_AMOUNT = "123456789012345678901234567.89"

    def test_equal_paid_and_refund_with_long_amount_yields_zero_balance(self):
        result = calculate(
            [beef_item()],
            paid=self.LONG_AMOUNT,
            refund=self.LONG_AMOUNT,
            reimbursed="0",
        )

        self.assertEqual(result["paid"], self.LONG_AMOUNT)
        self.assertEqual(result["refund"], self.LONG_AMOUNT)
        self.assertEqual(result["unreimbursed"], "0.00")
        self.assertEqual(result["warnings"], [])

    def test_full_reimbursement_with_long_amount_yields_zero_balance(self):
        result = calculate(
            [beef_item()],
            paid=self.LONG_AMOUNT,
            refund="0",
            reimbursed=self.LONG_AMOUNT,
        )

        self.assertEqual(result["paid"], self.LONG_AMOUNT)
        self.assertEqual(result["reimbursed"], self.LONG_AMOUNT)
        self.assertEqual(result["unreimbursed"], "0.00")
        self.assertEqual(result["warnings"], [])

    def test_long_equal_qty_and_received_are_matched_with_zero_difference(self):
        long_quantity = "1.0000000000000000000000000001"
        item = {
            "name": "高精度称重",
            "qty": long_quantity,
            "unit": "斤",
            "price": "1",
            "received": long_quantity,
            "received_unit": "斤",
        }

        result = calculate([item], paid="1")
        result_item = result["items"][0]

        self.assertEqual(result_item["received_in_purchase_unit"], long_quantity)
        self.assertEqual(result_item["difference"], "0")
        self.assertEqual(result_item["difference_unit"], "斤")
        self.assertEqual(result_item["status"], STATUS_MATCHED)
        self.assertEqual(result_item["status_label"], "数量一致")
        self.assertIsNone(result_item["difference_reason"])

    def test_subtraction_ignores_caller_localcontext_precision(self):
        with localcontext() as ctx:
            ctx.prec = 4
            result = calculate(
                [beef_item()],
                paid="560",
                refund="123.45",
                reimbursed="0",
            )

        self.assertEqual(result["paid"], "560.00")
        self.assertEqual(result["refund"], "123.45")
        self.assertEqual(result["reimbursed"], "0.00")
        self.assertEqual(result["unreimbursed"], "436.55")
        self.assertEqual(result["warnings"], [])


class ValidationTests(unittest.TestCase):
    def test_validation_error_is_value_error_subclass(self):
        self.assertTrue(issubclass(PurchaseValidationError, ValueError))
        with self.assertRaises(ValueError):
            calculate([], "0")

    def test_empty_or_wrong_type_items_rejected(self):
        with self.assertRaisesRegex(PurchaseValidationError, "不能为空"):
            calculate([], "0")
        with self.assertRaisesRegex(PurchaseValidationError, "不能为空"):
            calculate((), "0")

        bad_inputs = [
            None,
            {},
            "",
            "items",
            1,
            1.0,
            True,
            {"name": "牛肉"},
            (item for item in [beef_item()]),
        ]
        for bad in bad_inputs:
            with self.subTest(bad_type=type(bad).__name__):
                with self.assertRaises(PurchaseValidationError):
                    calculate(bad, "0")

    def test_item_must_be_mapping(self):
        for bad in (None, [], ["牛肉"], "牛肉", 1, 1.5, True):
            with self.subTest(bad=bad):
                with self.assertRaises(PurchaseValidationError):
                    calculate([bad], "0")

    def test_missing_required_item_fields_rejected(self):
        for field in ("name", "qty", "unit", "price"):
            with self.subTest(field=field):
                item = beef_item()
                item.pop(field)
                with self.assertRaisesRegex(PurchaseValidationError, field):
                    calculate([item], "560")

    def test_invalid_name_rejected(self):
        for bad in (None, "", "   ", 123, ["牛肉"], True):
            with self.subTest(name=bad):
                with self.assertRaisesRegex(PurchaseValidationError, "name"):
                    calculate([beef_item(name=bad)], "560")

    def test_invalid_purchase_unit_rejected(self):
        for bad in (None, "", "   ", 1, True, ["斤"]):
            with self.subTest(unit=bad):
                with self.assertRaisesRegex(PurchaseValidationError, "unit"):
                    calculate([beef_item(unit=bad)], "560")

    def test_invalid_qty_rejected(self):
        bad_values = [
            None,
            "",
            "   ",
            "abc",
            "1,000",
            "1e2",
            "1E3",
            "NaN",
            "sNaN",
            "Infinity",
            "-Infinity",
            "0",
            "0.000",
            "-0.001",
            "-1",
            "1.2.3",
            "--1",
            "12 3",
            "１２",
            1,
            1.0,
            True,
            Decimal("1"),
        ]
        for bad in bad_values:
            with self.subTest(qty=bad):
                with self.assertRaisesRegex(PurchaseValidationError, "qty"):
                    calculate([beef_item(qty=bad)], "560")

    def test_invalid_price_rejected(self):
        bad_values = [
            None,
            "",
            " ",
            "abc",
            "1,000",
            "1e2",
            "NaN",
            "Infinity",
            "-Infinity",
            "-0.001",
            "-1",
            28,
            28.0,
            True,
            Decimal("28"),
        ]
        for bad in bad_values:
            with self.subTest(price=bad):
                with self.assertRaisesRegex(PurchaseValidationError, "price"):
                    calculate([beef_item(price=bad)], "560")

    def test_invalid_order_amounts_rejected(self):
        bad_values = [
            None,
            "",
            " ",
            "abc",
            "1,000",
            "1e2",
            "NaN",
            "Infinity",
            "-Infinity",
            "-0.001",
            "-1",
            560,
            560.0,
            True,
            Decimal("560"),
        ]
        for argument in ("paid", "refund", "reimbursed"):
            for bad in bad_values:
                with self.subTest(argument=argument, value=bad):
                    kwargs = {"paid": "560", argument: bad}
                    with self.assertRaisesRegex(PurchaseValidationError, argument):
                        calculate([beef_item()], **kwargs)

    def test_invalid_received_rejected(self):
        bad_values = [
            "abc",
            "9.5kg",
            "1e2",
            "NaN",
            "sNaN",
            "Infinity",
            "-Infinity",
            "-0.001",
            "-1",
            "1,000",
            9.5,
            9,
            True,
            Decimal("9.5"),
        ]
        for bad in bad_values:
            with self.subTest(received=bad):
                with self.assertRaisesRegex(PurchaseValidationError, "received"):
                    calculate(
                        [beef_item(received=bad, received_unit="公斤")],
                        "560",
                    )

    def test_received_requires_nonempty_received_unit(self):
        item_missing_unit = beef_item()
        item_missing_unit.pop("received_unit")
        with self.assertRaisesRegex(PurchaseValidationError, "received_unit"):
            calculate([item_missing_unit], "560")

        for bad_unit in (None, "", "   ", 1, True, ["公斤"]):
            with self.subTest(received_unit=bad_unit):
                with self.assertRaisesRegex(PurchaseValidationError, "received_unit"):
                    calculate(
                        [beef_item(received="9.5", received_unit=bad_unit)],
                        "560",
                    )

        with self.assertRaisesRegex(PurchaseValidationError, "received_unit"):
            calculate(
                [beef_item(received="0", received_unit="")],
                "560",
            )

    def test_error_message_identifies_item_index_and_field(self):
        items = [
            beef_item(),
            {"name": "鸡蛋", "qty": "0", "unit": "公斤", "price": "10"},
        ]
        with self.assertRaisesRegex(PurchaseValidationError, "第 2 项.*qty"):
            calculate(items, "560")


if __name__ == "__main__":
    unittest.main(verbosity=2)