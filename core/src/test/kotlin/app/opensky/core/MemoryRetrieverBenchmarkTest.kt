package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRetrieverBenchmarkTest {

    private val baseMs = 1_760_000_000_000L
    private val dayMs = 86_400_000L

    private fun buildDataset(): List<MemoryFact> = listOf(
        // === Drinks (6 active, 2 superseded) ===
        MemoryFact(
            id = "drink_coffee_old",
            predicate = "coffee_order",
            objectValue = "焦糖玛奇朵 全脂奶 正常糖",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 120 * dayMs,
            validToMs = baseMs - 60 * dayMs,
            supersededById = "drink_coffee",
            rawSnippet = "以前喝焦糖玛奇朵加全脂奶"
        ),
        MemoryFact(
            id = "drink_coffee",
            predicate = "coffee_order",
            objectValue = "冰燕麦拿铁 少糖",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 60 * dayMs,
            pinned = true,
            lastUsedAtMs = baseMs - 1 * dayMs,
            rawSnippet = "点咖啡默认 iced oat milk latte less sugar 燕麦奶拿铁"
        ),
        MemoryFact(
            id = "drink_tea",
            predicate = "tea_preference",
            objectValue = "乌龙茶 无糖 去冰",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 40 * dayMs,
            lastUsedAtMs = baseMs - 4 * dayMs,
            rawSnippet = "奶茶和茶饮喜欢 oolong tea unsweetened"
        ),
        MemoryFact(
            id = "drink_water",
            predicate = "water_temp",
            objectValue = "温水 room temperature water",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 30 * dayMs,
            lastUsedAtMs = baseMs - 10 * dayMs,
            rawSnippet = "平时喝水不要冰水，要温开水"
        ),
        MemoryFact(
            id = "drink_matcha",
            predicate = "matcha_preference",
            objectValue = "抹茶拿铁 椰奶",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 25 * dayMs,
            lastUsedAtMs = baseMs - 5 * dayMs,
            rawSnippet = "下午茶偶尔点 matcha latte with coconut milk"
        ),
        MemoryFact(
            id = "drink_sparkling_old",
            predicate = "sparkling_water_brand",
            objectValue = "Perrier 巴黎水",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 90 * dayMs,
            validToMs = baseMs - 45 * dayMs,
            supersededById = "drink_sparkling",
            rawSnippet = "气泡水以前买巴黎水"
        ),
        MemoryFact(
            id = "drink_sparkling",
            predicate = "sparkling_water_brand",
            objectValue = "San Pellegrino 圣培露",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 45 * dayMs,
            lastUsedAtMs = baseMs - 7 * dayMs,
            rawSnippet = "气泡水只买圣培露原味"
        ),
        MemoryFact(
            id = "drink_alcohol",
            predicate = "alcohol_preference",
            objectValue = "不喝酒 no alcohol mocktail",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 80 * dayMs,
            lastUsedAtMs = baseMs - 14 * dayMs,
            rawSnippet = "聚餐只点无酒精饮品"
        ),

        // === Food & Allergies (7 active, 1 superseded) ===
        MemoryFact(
            id = "food_peanut",
            predicate = "allergy_peanut",
            objectValue = "花生严重过敏 peanut allergy",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 200 * dayMs,
            pinned = true,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "严禁含花生或花生酱的食物 severe peanut allergy"
        ),
        MemoryFact(
            id = "food_shellfish",
            predicate = "allergy_shellfish",
            objectValue = "海鲜贝类过敏 shellfish allergy",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 180 * dayMs,
            pinned = true,
            lastUsedAtMs = baseMs - 8 * dayMs,
            rawSnippet = "不要点虾蟹贝类等甲壳海鲜"
        ),
        MemoryFact(
            id = "food_spice_old",
            predicate = "spice_level",
            objectValue = "中辣 medium spicy",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 110 * dayMs,
            validToMs = baseMs - 50 * dayMs,
            supersededById = "food_spice",
            rawSnippet = "之前吃川菜能吃中辣"
        ),
        MemoryFact(
            id = "food_spice",
            predicate = "spice_level",
            objectValue = "微辣 不要太辣 mild spice",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 50 * dayMs,
            lastUsedAtMs = baseMs - 3 * dayMs,
            rawSnippet = "外卖备注少辣或者微辣"
        ),
        MemoryFact(
            id = "food_cilantro",
            predicate = "avoid_ingredient",
            objectValue = "不要香菜 no cilantro",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 70 * dayMs,
            lastUsedAtMs = baseMs - 6 * dayMs,
            rawSnippet = "点面条汤品一律免香菜和葱"
        ),
        MemoryFact(
            id = "food_lactose",
            predicate = "dietary_restriction",
            objectValue = "乳糖不耐受 lactose intolerant",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 150 * dayMs,
            lastUsedAtMs = baseMs - 9 * dayMs,
            rawSnippet = "喝牛奶肚子不舒服，换植物奶"
        ),
        MemoryFact(
            id = "food_breakfast",
            predicate = "breakfast_preference",
            objectValue = "全麦吐司 牛油果 水煮蛋",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 35 * dayMs,
            lastUsedAtMs = baseMs - 5 * dayMs,
            rawSnippet = "healthy breakfast avocado toast boiled egg"
        ),
        MemoryFact(
            id = "food_dinner",
            predicate = "cuisine_favorite",
            objectValue = "日式拉面 刺身 寿司",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 20 * dayMs,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "favorite dinner spot Japanese ramen and sushi"
        ),

        // === Travel / Flights / Hotels (6 active, 1 superseded) ===
        MemoryFact(
            id = "travel_airline",
            predicate = "preferred_airline",
            objectValue = "国泰航空 Cathay Pacific",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 100 * dayMs,
            lastUsedAtMs = baseMs - 12 * dayMs,
            rawSnippet = "国际航班优先飞国泰航空 Oneworld"
        ),
        MemoryFact(
            id = "travel_seat",
            predicate = "flight_seat_preference",
            objectValue = "靠窗座位 window seat",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 95 * dayMs,
            lastUsedAtMs = baseMs - 15 * dayMs,
            rawSnippet = "选座喜欢靠窗不要靠过道"
        ),
        MemoryFact(
            id = "travel_airport",
            predicate = "home_airport",
            objectValue = "SFO 旧金山国际机场",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 160 * dayMs,
            lastUsedAtMs = baseMs - 18 * dayMs,
            rawSnippet = "常出发机场 San Francisco International Airport SFO"
        ),
        MemoryFact(
            id = "travel_hotel_old",
            predicate = "preferred_hotel_chain",
            objectValue = "Hilton 希尔顿",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 140 * dayMs,
            validToMs = baseMs - 70 * dayMs,
            supersededById = "travel_hotel",
            rawSnippet = "以前出差住希尔顿酒店"
        ),
        MemoryFact(
            id = "travel_hotel",
            predicate = "preferred_hotel_chain",
            objectValue = "Hyatt 凯悦酒店",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 70 * dayMs,
            lastUsedAtMs = baseMs - 6 * dayMs,
            rawSnippet = "出差住宿优先 Hyatt Globalist 凯悦"
        ),
        MemoryFact(
            id = "travel_room",
            predicate = "hotel_room_preference",
            objectValue = "高层安静无烟大床房 quiet high floor king bed",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 65 * dayMs,
            lastUsedAtMs = baseMs - 11 * dayMs,
            rawSnippet = "远离电梯 non-smoking king room"
        ),
        MemoryFact(
            id = "travel_checkin",
            predicate = "flight_baggage",
            objectValue = "只带登机箱 carry-on only",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 55 * dayMs,
            lastUsedAtMs = baseMs - 16 * dayMs,
            rawSnippet = "短途出行不托运行李"
        ),

        // === Contacts / Aliases (5 active, 1 superseded) ===
        MemoryFact(
            id = "contact_mom",
            subject = "mom",
            predicate = "alias_name",
            objectValue = "林女士 妈妈",
            kind = FactKind.ALIAS,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 300 * dayMs,
            lastUsedAtMs = baseMs - 3 * dayMs,
            rawSnippet = "微信备注母上大人 call mom"
        ),
        MemoryFact(
            id = "contact_boss_old",
            subject = "manager",
            predicate = "manager_name",
            objectValue = "David Chen",
            kind = FactKind.ALIAS,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 250 * dayMs,
            validToMs = baseMs - 90 * dayMs,
            supersededById = "contact_boss",
            rawSnippet = "前任直属上司老板 David Chen"
        ),
        MemoryFact(
            id = "contact_boss",
            subject = "manager",
            predicate = "manager_name",
            objectValue = "Sarah Lin 直属老板",
            kind = FactKind.ALIAS,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 90 * dayMs,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "现在的 manager 汇报对象是 Sarah Lin"
        ),
        MemoryFact(
            id = "contact_partner",
            subject = "partner",
            predicate = "alias_name",
            objectValue = "Alex 伴侣",
            kind = FactKind.ALIAS,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 220 * dayMs,
            lastUsedAtMs = baseMs - 1 * dayMs,
            rawSnippet = "周末约会 dinner with Alex"
        ),
        MemoryFact(
            id = "contact_doctor",
            subject = "dentist",
            predicate = "clinic_name",
            objectValue = "SmileCare 牙科诊所 Dr. Wang",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 130 * dayMs,
            lastUsedAtMs = baseMs - 20 * dayMs,
            rawSnippet = "定期洗牙看牙医 dentist appointment"
        ),
        MemoryFact(
            id = "contact_colleague",
            subject = "colleague",
            predicate = "design_lead",
            objectValue = "Kevin Zhou 设计负责人",
            kind = FactKind.ALIAS,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 40 * dayMs,
            lastUsedAtMs = baseMs - 4 * dayMs,
            rawSnippet = "UI 评审找 Kevin Zhou UX designer"
        ),

        // === Delivery / Address (5 active, 1 superseded) ===
        MemoryFact(
            id = "addr_home_old",
            predicate = "home_address",
            objectValue = "120 Market St San Francisco",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 365 * dayMs,
            validToMs = baseMs - 120 * dayMs,
            supersededById = "addr_home",
            rawSnippet = "搬家前的旧家庭住址"
        ),
        MemoryFact(
            id = "addr_home",
            predicate = "home_address",
            objectValue = "880 Castro St Mountain View 家庭住址",
            kind = FactKind.FACT,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 120 * dayMs,
            pinned = true,
            lastUsedAtMs = baseMs - 1 * dayMs,
            rawSnippet = "家里收货地址 home delivery address Mountain View"
        ),
        MemoryFact(
            id = "addr_office",
            predicate = "office_address",
            objectValue = "1600 Amphitheatre Pkwy 公司地址",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 110 * dayMs,
            lastUsedAtMs = baseMs - 3 * dayMs,
            rawSnippet = "工作日外卖送到公司前台 office address"
        ),
        MemoryFact(
            id = "addr_dropoff",
            predicate = "delivery_instruction",
            objectValue = "放在门口不要敲门 leave at door",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 75 * dayMs,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "外卖无接触配送 do not ring bell"
        ),
        MemoryFact(
            id = "addr_gate",
            predicate = "building_gate_code",
            objectValue = "门禁密码 #4829",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 60 * dayMs,
            lastUsedAtMs = baseMs - 10 * dayMs,
            rawSnippet = "公寓大门 gate code keypad entry"
        ),
        MemoryFact(
            id = "addr_phone",
            predicate = "delivery_phone_tail",
            objectValue = "尾号 6721",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 100 * dayMs,
            lastUsedAtMs = baseMs - 14 * dayMs,
            rawSnippet = "快递柜取件手机尾号 phone last four digits"
        ),

        // === Work / Meetings (5 active, 0 superseded) ===
        MemoryFact(
            id = "work_hours",
            predicate = "working_hours",
            objectValue = "上午 9 点到下午 6 点 9am to 6pm",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 180 * dayMs,
            lastUsedAtMs = baseMs - 4 * dayMs,
            rawSnippet = "工作时间不要在晚上安排会议"
        ),
        MemoryFact(
            id = "work_standup",
            predicate = "daily_standup",
            objectValue = "每天早上 10:00 站会 standup",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 90 * dayMs,
            lastUsedAtMs = baseMs - 1 * dayMs,
            rawSnippet = "团队每日晨会 daily sync 10am"
        ),
        MemoryFact(
            id = "work_focus",
            predicate = "focus_time_block",
            objectValue = "周三下午专注时间 no meetings",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 85 * dayMs,
            lastUsedAtMs = baseMs - 5 * dayMs,
            rawSnippet = "Wednesday afternoon focus block deep work"
        ),
        MemoryFact(
            id = "work_duration",
            predicate = "default_meeting_length",
            objectValue = "默认 30 分钟会议 30 min",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 60 * dayMs,
            lastUsedAtMs = baseMs - 8 * dayMs,
            rawSnippet = "invite duration prefer half hour 25 minutes"
        ),
        MemoryFact(
            id = "work_timezone",
            predicate = "work_timezone",
            objectValue = "America/Los_Angeles 太平洋时间 PST",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 150 * dayMs,
            lastUsedAtMs = baseMs - 11 * dayMs,
            rawSnippet = "日程默认时区 Pacific Time"
        ),

        // === Shopping (5 active, 1 superseded) ===
        MemoryFact(
            id = "shop_shoe",
            predicate = "shoe_size",
            objectValue = "US 9.5 欧码 43",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 200 * dayMs,
            lastUsedAtMs = baseMs - 21 * dayMs,
            rawSnippet = "买运动鞋跑鞋尺码 sneaker size"
        ),
        MemoryFact(
            id = "shop_shirt",
            predicate = "shirt_size",
            objectValue = "M 码 Medium",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 190 * dayMs,
            lastUsedAtMs = baseMs - 22 * dayMs,
            rawSnippet = "衣服T恤尺码 apparel size"
        ),
        MemoryFact(
            id = "shop_grocery",
            predicate = "grocery_store",
            objectValue = "Trader Joe's 和 Whole Foods",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 70 * dayMs,
            lastUsedAtMs = baseMs - 3 * dayMs,
            rawSnippet = "平时买菜去超市 grocery shopping"
        ),
        MemoryFact(
            id = "shop_card_old",
            predicate = "default_payment_card",
            objectValue = "Amex Gold 运通金卡",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 140 * dayMs,
            validToMs = baseMs - 40 * dayMs,
            supersededById = "shop_card",
            rawSnippet = "旧的默认付款信用卡"
        ),
        MemoryFact(
            id = "shop_card",
            predicate = "default_payment_card",
            objectValue = "Chase Sapphire 蓝宝石信用卡",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 40 * dayMs,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "网购和餐饮默认刷 Chase Sapphire Preferred"
        ),
        MemoryFact(
            id = "shop_headphones",
            predicate = "electronics_brand",
            objectValue = "Sony 降噪耳机 WH-1000XM5",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 100 * dayMs,
            lastUsedAtMs = baseMs - 19 * dayMs,
            rawSnippet = "noise cancelling headphones 索尼耳机"
        ),

        // === Apps (5 active, 1 superseded) ===
        MemoryFact(
            id = "app_nav",
            predicate = "navigation_app",
            objectValue = "Google Maps 谷歌地图",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 160 * dayMs,
            lastUsedAtMs = baseMs - 4 * dayMs,
            rawSnippet = "开车导航默认用 Google Maps"
        ),
        MemoryFact(
            id = "app_music",
            predicate = "music_app",
            objectValue = "Spotify 音乐",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 155 * dayMs,
            lastUsedAtMs = baseMs - 2 * dayMs,
            rawSnippet = "听歌和播客 podcast 用 Spotify"
        ),
        MemoryFact(
            id = "app_chat_old",
            predicate = "primary_chat_app",
            objectValue = "Telegram 电报",
            kind = FactKind.PREFERENCE,
            source = MemorySource.INFERRED_HABIT,
            validFromMs = baseMs - 180 * dayMs,
            validToMs = baseMs - 80 * dayMs,
            supersededById = "app_chat",
            rawSnippet = "以前聊天主要用 Telegram"
        ),
        MemoryFact(
            id = "app_chat",
            predicate = "primary_chat_app",
            objectValue = "WeChat 微信",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_CORRECTION,
            validFromMs = baseMs - 80 * dayMs,
            lastUsedAtMs = baseMs - 1 * dayMs,
            rawSnippet = "发消息给家人朋友优先用微信 WeChat"
        ),
        MemoryFact(
            id = "app_food",
            predicate = "food_delivery_app",
            objectValue = "DoorDash 美团外卖",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 75 * dayMs,
            lastUsedAtMs = baseMs - 3 * dayMs,
            rawSnippet = "点餐外卖常用 DoorDash"
        ),
        MemoryFact(
            id = "app_ride",
            predicate = "rideshare_app",
            objectValue = "Uber 打车",
            kind = FactKind.PREFERENCE,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseMs - 90 * dayMs,
            lastUsedAtMs = baseMs - 6 * dayMs,
            rawSnippet = "去机场叫车用 Uber Comfort"
        )
    )

    private val supersededIds = setOf(
        "drink_coffee_old",
        "drink_sparkling_old",
        "food_spice_old",
        "travel_hotel_old",
        "contact_boss_old",
        "addr_home_old",
        "shop_card_old",
        "app_chat_old"
    )

    private val benchmarkQueries: List<Pair<String, String>> = listOf(
        // Drinks (10)
        "我平时喝什么咖啡" to "drink_coffee",
        "iced oat milk latte" to "drink_coffee",
        "点一杯拿铁少糖" to "drink_coffee",
        "茶饮喜欢什么口味" to "drink_tea",
        "oolong tea" to "drink_tea",
        "喝水喜欢冰的还是温水" to "drink_water",
        "抹茶拿铁配什么奶" to "drink_matcha",
        "气泡水买什么牌子" to "drink_sparkling",
        "sparkling water brand" to "drink_sparkling",
        "聚餐喝不喝酒" to "drink_alcohol",

        // Food & Allergies (10)
        "花生过敏吗" to "food_peanut",
        "peanut allergy" to "food_peanut",
        "海鲜贝类过敏" to "food_shellfish",
        "shellfish allergy" to "food_shellfish",
        "吃辣程度" to "food_spice",
        "辣" to "food_spice",
        "不要香菜" to "food_cilantro",
        "乳糖不耐受" to "food_lactose",
        "健康早餐吃什么" to "food_breakfast",
        "favorite dinner Japanese ramen" to "food_dinner",

        // Travel (8)
        "国际航班首选航空公司" to "travel_airline",
        "Cathay Pacific" to "travel_airline",
        "飞机选座喜欢哪里" to "travel_seat",
        "常出发机场 SFO" to "travel_airport",
        "出差住什么酒店" to "travel_hotel",
        "preferred hotel chain" to "travel_hotel",
        "酒店房间有什么要求" to "travel_room",
        "飞行带行李箱吗" to "travel_checkin",

        // Contacts / Aliases (7)
        "妈妈微信备注" to "contact_mom",
        "现在的直属老板是谁" to "contact_boss",
        "who is my manager" to "contact_boss",
        "周末和谁约会 Alex" to "contact_partner",
        "牙医诊所名字" to "contact_doctor",
        "dentist clinic" to "contact_doctor",
        "设计负责人是谁 Kevin" to "contact_colleague",

        // Delivery / Address (7)
        "家里收货地址" to "addr_home",
        "home address Mountain View" to "addr_home",
        "公司地址在哪里" to "addr_office",
        "外卖配送备注" to "addr_dropoff",
        "leave at door" to "addr_dropoff",
        "公寓门禁密码" to "addr_gate",
        "快递手机尾号" to "addr_phone",

        // Work / Meetings (6)
        "工作时间是什么时候" to "work_hours",
        "每天早上站会几点" to "work_standup",
        "周三下午能约会议吗" to "work_focus",
        "focus block Wednesday" to "work_focus",
        "默认会议时长" to "work_duration",
        "日程默认时区 PST" to "work_timezone",

        // Shopping (6)
        "运动鞋尺码多大" to "shop_shoe",
        "衣服T恤尺码" to "shop_shirt",
        "平时去哪个超市买菜" to "shop_grocery",
        "默认刷哪张信用卡" to "shop_card",
        "default payment card" to "shop_card",
        "降噪耳机型号 Sony" to "shop_headphones",

        // Apps (6)
        "开车导航用什么软件" to "app_nav",
        "听歌播客用什么 app" to "app_music",
        "给家人发消息用什么" to "app_chat",
        "primary chat app" to "app_chat",
        "外卖软件用哪个 DoorDash" to "app_food",
        "去机场打车用什么" to "app_ride"
    )

    @Test
    fun datasetHasExpectedSizeAndSupersededFacts() {
        val dataset = buildDataset()
        assertTrue("Expected 45+ facts, got ${dataset.size}", dataset.size >= 45)
        val inactiveCount = dataset.count { !it.isActive() }
        assertEquals("Expected 8 superseded facts", 8, inactiveCount)
        assertEquals("Expected 60 distinct queries", 60, benchmarkQueries.map { it.first }.toSet().size)
    }

    @Test
    fun benchmarkRecallAt3MeetsTargetAndExcludesSuperseded() {
        val dataset = buildDataset()
        val retriever = MemoryRetriever()

        var hitsAt3 = 0
        val misses = mutableListOf<String>()

        for ((query, expectedId) in benchmarkQueries) {
            val results = retriever.retrieve(query, dataset, topK = 3, nowMs = baseMs)
            val returnedIds = results.map { it.fact.id }

            // Zero superseded facts may ever be returned
            for (id in returnedIds) {
                assertFalse("Superseded fact $id returned for query: $query", id in supersededIds)
            }

            if (expectedId in returnedIds) {
                hitsAt3++
            } else {
                misses.add("query='$query' expected=$expectedId got=$returnedIds")
            }
        }

        val recallAt3 = hitsAt3.toDouble() / benchmarkQueries.size.toDouble()
        assertTrue(
            "Recall@3 was $recallAt3 ($hitsAt3/${benchmarkQueries.size}), expected >= 0.90. Misses: $misses",
            recallAt3 >= 0.90
        )
    }

    @Test
    fun supersededFactsNeverReturnedEvenOnExactOldValueQuery() {
        val dataset = buildDataset()
        val retriever = MemoryRetriever()

        val oldQueries = listOf(
            "焦糖玛奇朵",
            "Perrier 巴黎水",
            "中辣",
            "Hilton 希尔顿",
            "David Chen",
            "120 Market St",
            "Amex Gold 运通金卡",
            "Telegram 电报"
        )

        for (query in oldQueries) {
            val results = retriever.retrieve(query, dataset, topK = 5, nowMs = baseMs)
            for (scored in results) {
                assertTrue("Returned inactive fact ${scored.fact.id}", scored.fact.isActive())
                assertFalse("Returned superseded fact ${scored.fact.id}", scored.fact.id in supersededIds)
            }
        }
    }

    @Test
    fun excludePinnedInSegment2FiltersPinnedFacts() {
        val dataset = buildDataset()
        val retriever = MemoryRetriever()

        val withPinned = retriever.retrieve("冰燕麦拿铁", dataset, topK = 3, nowMs = baseMs, excludePinnedInSegment2 = false)
        assertTrue(withPinned.any { it.fact.id == "drink_coffee" && it.fact.pinned })

        val withoutPinned = retriever.retrieve("冰燕麦拿铁", dataset, topK = 5, nowMs = baseMs, excludePinnedInSegment2 = true)
        assertTrue("All returned facts must be unpinned", withoutPinned.none { it.fact.pinned })
        assertFalse("Pinned coffee fact should be excluded", withoutPinned.any { it.fact.id == "drink_coffee" })
    }

    @Test
    fun semanticRrfRecallsZeroLexicalOverlapSynonymQuery() {
        val facts = listOf(
            MemoryFact(
                id = "syn_pet",
                predicate = "pet_ownership",
                objectValue = "家里养了一只橘猫",
                kind = FactKind.FACT,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseMs - 10 * dayMs,
                rawSnippet = "每天晚上喂猫粮"
            ),
            MemoryFact(
                id = "syn_car",
                predicate = "vehicle_model",
                objectValue = "Tesla Model 3 白色",
                kind = FactKind.FACT,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseMs - 15 * dayMs,
                rawSnippet = "通勤开电动车"
            )
        )

        // Lexical-only retriever must NOT return the cat fact for a zero-overlap synonym query
        val lexicalOnly = MemoryRetriever(NoOpEmbeddingBackend)
        val lexResults = lexicalOnly.retrieve("feline companion", facts, topK = 3, nowMs = baseMs)
        assertTrue("Expected zero lexical hits for 'feline companion'", lexResults.isEmpty())

        // Fake semantic backend aligns "feline companion" with the cat memory
        val fakeBackend = object : MemoryEmbeddingBackend {
            override val name: String = "fake-synonym"
            override fun embed(text: String): FloatArray? {
                val lower = text.lowercase()
                return when {
                    lower.contains("feline") || lower.contains("橘猫") || lower.contains("猫粮") ->
                        floatArrayOf(1.0f, 0.0f)
                    lower.contains("tesla") || lower.contains("电动车") ->
                        floatArrayOf(0.0f, 1.0f)
                    else -> floatArrayOf(0.1f, 0.1f)
                }
            }
        }

        val hybrid = MemoryRetriever(fakeBackend)
        val hybridResults = hybrid.retrieve("feline companion", facts, topK = 3, nowMs = baseMs)
        assertFalse("Expected hybrid RRF to recall synonym match", hybridResults.isEmpty())
        assertEquals("syn_pet", hybridResults.first().fact.id)
        assertEquals(0.0, hybridResults.first().lexicalScore, 1e-9)
        assertTrue(hybridResults.first().semanticScore > 0.99)
    }

    @Test
    fun edgeCasesReturnEmptyList() {
        val dataset = buildDataset()
        val retriever = MemoryRetriever()

        assertTrue(retriever.retrieve("", dataset, topK = 5, nowMs = baseMs).isEmpty())
        assertTrue(retriever.retrieve("   ", dataset, topK = 5, nowMs = baseMs).isEmpty())
        assertTrue(retriever.retrieve("拿铁", emptyList(), topK = 5, nowMs = baseMs).isEmpty())
        assertTrue(retriever.retrieve("拿铁", dataset, topK = 0, nowMs = baseMs).isEmpty())
        assertTrue(retriever.retrieve("quantum_flux_nonexistent_xyz", dataset, topK = 5, nowMs = baseMs).isEmpty())
    }
}
