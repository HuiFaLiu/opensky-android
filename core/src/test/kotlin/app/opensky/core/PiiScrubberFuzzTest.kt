package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PiiScrubberFuzzTest {

    private fun computeLuhnCheckDigit(prefix: String): Int {
        var sum = 0
        var alternate = true
        for (i in prefix.length - 1 downTo 0) {
            var n = prefix[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return (10 - (sum % 10)) % 10
    }

    private fun makeLuhnCard(rng: Random, length: Int, prefix: String): String {
        val body = StringBuilder(prefix)
        while (body.length < length - 1) {
            body.append(rng.nextInt(0, 10))
        }
        body.append(computeLuhnCheckDigit(body.toString()))
        return body.toString()
    }

    private fun toFullwidth(s: String): String = buildString {
        for (ch in s) {
            append(
                when (ch) {
                    in '0'..'9' -> '０' + (ch - '0')
                    'X' -> 'Ｘ'
                    'x' -> 'ｘ'
                    '-' -> '－'
                    else -> ch
                }
            )
        }
    }

    private fun groupBy4(digits: String, sep: String): String =
        digits.chunked(4).joinToString(sep)

    private fun randomAlnum(rng: Random, len: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return buildString(len) {
            repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) }
        }
    }

    @Test
    fun `fuzz 520 synthetic PII strings produce zero leaks`() {
        val rng = Random(4902026)
        val cases = mutableListOf<Pair<String, String>>() // (input, rawSecretToCheckAbsent)

        // 1. 100 valid Luhn bank cards (plain, spaces, dashes, fullwidth digits)
        val cardPrefixes = listOf("4", "51", "52", "53", "6222", "6214")
        val cardLengths = listOf(13, 15, 16, 18, 19)
        for (i in 0 until 100) {
            val prefix = cardPrefixes[i % cardPrefixes.size]
            val len = cardLengths[i % cardLengths.size]
            val card = makeLuhnCard(rng, len, prefix)
            assertTrue("Generated card must pass Luhn: $card", PiiScrubber.passesLuhn(card))
            val formatted = when (i % 5) {
                0 -> card
                1 -> groupBy4(card, " ")
                2 -> groupBy4(card, "-")
                3 -> toFullwidth(card)
                else -> toFullwidth(groupBy4(card, "-"))
            }
            cases.add("卡号 $formatted 请帮我记住" to card)
            // Also verify the formatted form itself is absent
            val res = PiiScrubber.scrub("卡号 $formatted 请帮我记住")
            assertTrue("Expected blocked for bank card case #$i: $formatted", res.blocked)
            assertTrue("Expected BANK_CARD category for #$i", res.matchedCategories.contains(PiiScrubber.CATEGORY_BANK_CARD))
            assertFalse("Raw card leaked in #$i: ${res.cleanText}", res.cleanText.contains(card))
            assertFalse("Formatted card leaked in #$i: ${res.cleanText}", res.cleanText.contains(formatted))
        }

        // 2. 100 Chinese 18-char Resident IDs (plain, X, x, fullwidth)
        val checkChars = listOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'X', 'x')
        for (i in 0 until 100) {
            val digits17 = "110101" +
                "${rng.nextInt(1970, 2005)}" +
                "${rng.nextInt(1, 13).toString().padStart(2, '0')}" +
                "${rng.nextInt(1, 29).toString().padStart(2, '0')}" +
                "${rng.nextInt(100, 999)}"
            val id = digits17 + checkChars[i % checkChars.size]
            val input = when (i % 3) {
                0 -> "身份证号：$id"
                1 -> "id=${toFullwidth(id)}"
                else -> "请记录 $id 谢谢"
            }
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for CN ID #$i: $input", res.blocked)
            val expectedCategory = if (id.all { it in '0'..'9' } && PiiScrubber.passesLuhn(id)) {
                PiiScrubber.CATEGORY_BANK_CARD
            } else {
                PiiScrubber.CATEGORY_CN_ID
            }
            assertTrue("Expected $expectedCategory category for #$i (got ${res.matchedCategories})", res.matchedCategories.contains(expectedCategory))
            assertFalse("CN ID leaked in #$i: ${res.cleanText}", res.cleanText.contains(id, ignoreCase = true))
            assertFalse("CN ID prefix leaked in #$i: ${res.cleanText}", res.cleanText.contains(digits17))
            cases.add(input to id)
        }

        // 3. 100 OTP / verification codes (4-8 digits)
        val otpLabels = listOf("验证码", "动态码", "校验码", "OTP", "verification code")
        for (i in 0 until 100) {
            val len = 4 + (i % 5) // 4..8 digits
            val code = buildString {
                repeat(len) { append(rng.nextInt(0, 10)) }
            }
            val label = otpLabels[i % otpLabels.size]
            val sep = listOf("：", "是 ", ": ", " ", "为")[i % 5]
            val displayCode = if (i % 4 == 0) toFullwidth(code) else code
            val input = "您的$label$sep$displayCode，5分钟内有效"
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for OTP #$i: $input", res.blocked)
            assertTrue("Expected OTP category for #$i", res.matchedCategories.contains(PiiScrubber.CATEGORY_OTP))
            assertFalse("OTP leaked in #$i: ${res.cleanText}", res.cleanText.contains(code))
            cases.add(input to code)
        }

        // 4. 100 API keys / tokens
        for (i in 0 until 100) {
            val secret = when (i % 6) {
                0 -> "sk-${randomAlnum(rng, 24)}"
                1 -> "AIza${randomAlnum(rng, 32)}"
                2 -> "ghp_${randomAlnum(rng, 30)}"
                3 -> "Bearer ${randomAlnum(rng, 24)}"
                4 -> randomAlnum(rng, 20)
                else -> randomAlnum(rng, 22)
            }
            val input = when (i % 6) {
                4 -> "token=$secret"
                5 -> "api_key=$secret"
                else -> "Authorization: $secret"
            }
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for API key #$i: $input", res.blocked)
            assertTrue("Expected API_KEY category for #$i", res.matchedCategories.contains(PiiScrubber.CATEGORY_API_KEY))
            assertFalse("API key leaked in #$i: ${res.cleanText}", res.cleanText.contains(secret))
            cases.add(input to secret)
        }

        // 5. 60 passwords / PINs
        val pwdLabels = listOf("密码：", "支付密码：", "密码是", "password=", "passwd:", "pin=")
        for (i in 0 until 60) {
            val secret = if (i % 6 == 5) {
                (1000..999999).random(rng).toString()
            } else {
                "P@${randomAlnum(rng, 8)}"
            }
            val input = "${pwdLabels[i % pwdLabels.size]}$secret"
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for password #$i: $input", res.blocked)
            assertTrue("Expected PASSWORD category for #$i", res.matchedCategories.contains(PiiScrubber.CATEGORY_PASSWORD))
            assertFalse("Password leaked in #$i: ${res.cleanText}", res.cleanText.contains(secret))
            cases.add(input to secret)
        }

        // 6. 40 CVV / CVC / 安全码
        val cvvLabels = listOf("cvv:", "CVV ", "cvc=", "安全码：")
        for (i in 0 until 40) {
            val cvv = rng.nextInt(100, 9999).toString()
            val input = "${cvvLabels[i % cvvLabels.size]}$cvv"
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for CVV #$i: $input", res.blocked)
            assertTrue("Expected PASSWORD category for CVV #$i", res.matchedCategories.contains(PiiScrubber.CATEGORY_PASSWORD))
            assertFalse("CVV leaked in #$i: ${res.cleanText}", res.cleanText.contains(cvv))
            cases.add(input to cvv)
        }

        // 7. 20 sensitive medical / health diagnosis strings
        val medInputs = listOf(
            "病历号：BL20260001" to "BL20260001",
            "病历号: MED998877" to "MED998877",
            "诊断结果：重度脂肪肝" to "重度脂肪肝",
            "诊断结果: 急性支气管炎" to "急性支气管炎",
            "艾滋抗体阳性" to "艾滋",
            "抑郁症处方 舍曲林" to "抑郁症处方",
            "体检报告编号：TJ20261224" to "TJ20261224",
            "体检报告编号: 8877665544" to "8877665544",
            "病历号=HX10001" to "HX10001",
            "病历号是A12345" to "A12345",
            "诊断结果：高血压二级" to "高血压二级",
            "诊断结果：糖尿病" to "糖尿病",
            "患者艾滋筛查" to "艾滋",
            "开具抑郁症处方药" to "抑郁症处方",
            "体检报告编号=RP990011" to "RP990011",
            "病历号：CY2026002" to "CY2026002",
            "诊断结果：胃溃疡" to "胃溃疡",
            "艾滋病病毒载量" to "艾滋",
            "抑郁症处方记录" to "抑郁症处方",
            "体检报告编号：2026120099" to "2026120099"
        )
        for ((input, secret) in medInputs) {
            val res = PiiScrubber.scrub(input)
            assertTrue("Expected blocked for medical string: $input", res.blocked)
            assertTrue("Expected MEDICAL category for: $input", res.matchedCategories.contains(PiiScrubber.CATEGORY_MEDICAL))
            assertFalse("Medical secret leaked: ${res.cleanText}", res.cleanText.contains(secret))
            cases.add(input to secret)
        }

        assertTrue("Expected at least 500 fuzz cases, got ${cases.size}", cases.size >= 500)
    }

    @Test
    fun `normal Chinese preferences and UI labels have zero false positives`() {
        val benignInputs = listOf(
            "少冰半糖",
            "晚上7点半闹钟",
            "美团点冰美式",
            "帮我点一杯瑞幸拿铁",
            "不要香菜",
            "忘记密码",
            "API Key设置",
            "明天早上8点提醒我开会",
            "淘宝搜小米15 Pro ¥5199",
            "常用外卖地址是公司楼下"
        )
        for (input in benignInputs) {
            val res = PiiScrubber.scrub(input)
            assertFalse("False positive for benign input '$input': $res", res.blocked)
            assertTrue("Expected empty matchedCategories for '$input'", res.matchedCategories.isEmpty())
            assertEquals("Benign text should be unchanged", input, res.cleanText)
            assertFalse("containsHardBlockedPii should be false for '$input'", PiiScrubber.containsHardBlockedPii(input))
        }
    }

    @Test
    fun `redactForLog scrubs and truncates long strings`() {
        val secret = "sk-1234567890abcdefABCDEF"
        val longInput = "prefix $secret " + "a".repeat(400)
        val logged = PiiScrubber.redactForLog(longInput)
        assertFalse("Log output must not contain secret", logged.contains(secret))
        assertTrue("Log output must be truncated with ellipsis", logged.endsWith("…"))
        assertTrue("Log output length should be <= 361", logged.length <= 361)
    }
}
