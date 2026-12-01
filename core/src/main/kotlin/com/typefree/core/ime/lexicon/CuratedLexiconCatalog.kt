package com.typefree.core.ime.lexicon

/**
 * Specification for a built-in curated Chinese lexicon pack that users can toggle on/off
 * with one tap in "键盘 → 词库管理". All words are pure Hanzi, strictly offline, and mounted
 * into `rime_ice.dict.yaml` so 14-key/26-key Flypy, Full Pinyin, and T9 share them seamlessly.
 */
data class CuratedLexiconPackSpec(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val defaultWeight: Int,
    val words: List<String>,
    val explicitPinyinOverrides: Map<String, String> = emptyMap()
) {
    val wordCount: Int get() = words.size
}

/**
 * Curated open-domain Chinese lexicon packs:
 * 1. [PACK_ID_IDIOMS] — Everyday idioms, proverbs, and folk sayings
 * 2. [PACK_ID_DAILY_LIFE] — Everyday life, food/delivery, transit, medical, home & workplace terms
 * 3. [PACK_ID_SLANG_TRENDS] — Contemporary social/internet slang & modern AI/tech vocabulary
 */
object CuratedLexiconCatalog {
    const val PACK_ID_IDIOMS = "builtin_idioms"
    const val PACK_ID_DAILY_LIFE = "builtin_daily_life"
    const val PACK_ID_SLANG_TRENDS = "builtin_slang_trends"

    val PACK_IDS: Set<String> = setOf(
        PACK_ID_IDIOMS,
        PACK_ID_DAILY_LIFE,
        PACK_ID_SLANG_TRENDS
    )

    fun isCuratedPackId(id: String): Boolean = id in PACK_IDS

    fun allPacks(): List<CuratedLexiconPackSpec> = ALL_PACKS

    fun findPack(id: String): CuratedLexiconPackSpec? = ALL_PACKS.firstOrNull { it.id == id }

    /**
     * Converts all words in [packId] into standard Rime [LexiconWordEntry] records using explicit
     * polyphone overrides first and [LocalHanziPinyinConverter] for standard readings.
     */
    fun buildEntries(
        packId: String,
        converter: LocalHanziPinyinConverter
    ): List<LexiconWordEntry> {
        val pack = findPack(packId) ?: return emptyList()
        val dedup = LinkedHashMap<String, LexiconWordEntry>(pack.words.size)
        for (rawWord in pack.words) {
            val word = rawWord.trim()
            if (word.isEmpty() || !LocalHanziPinyinConverter.isPureHanzi(word)) continue
            if (dedup.containsKey(word)) continue
            val explicit = pack.explicitPinyinOverrides[word]
                ?.let { LocalHanziPinyinConverter.normalizePinyinSequence(it, expectedWord = word) }
            val pinyin = explicit ?: converter.convert(word, PinyinAnnotateMode.STANDARD) ?: continue
            dedup[word] = LexiconWordEntry(
                word = word,
                pinyin = pinyin,
                weight = pack.defaultWeight
            )
        }
        return dedup.values.toList()
    }

    private val IDIOMS_WORDS: List<String> = listOf(
        // 高频四字成语（补齐精简词库常见漏词与长语块）
        "不以为然", "事半功倍", "事倍功半", "水落石出", "一言难尽", "歪打正着", "雪中送炭", "锦上添花",
        "骑虎难下", "画龙点睛", "一举两得", "一箭双雕", "半途而废", "破釜沉舟", "未雨绸缪", "顺水推舟",
        "不约而同", "不谋而合", "一针见血", "哭笑不得", "啼笑皆非", "莫名其妙", "心照不宣", "实事求是",
        "大功告成", "得不偿失", "因祸得福", "一马当先", "宁缺毋滥", "精益求精", "循序渐进", "潜移默化",
        "持之以恒", "坚持不懈", "脚踏实地", "实话实说", "言简意赅", "直截了当", "开门见山", "一目了然",
        "显而易见", "不言而喻", "无可厚非", "无可挑剔", "无微不至", "无精打采", "无所适从", "无济于事",
        "无动于衷", "无影无踪", "无忧无虑", "无拘无束", "无独有偶", "无中生有", "无懈可击", "力所能及",
        "力不从心", "竭尽全力", "全力以赴", "游刃有余", "得心应手", "轻车熟路", "驾轻就熟", "胸有成竹",
        "成竹在胸", "运筹帷幄", "稳操胜券", "十拿九稳", "万无一失", "水到渠成", "顺理成章", "自然而然",
        "顺其自然", "随机应变", "见机行事", "因地制宜", "因材施教", "对症下药", "量力而行", "适可而止",
        "点到为止", "恰到好处", "恰如其分", "相得益彰", "相辅相成", "相提并论", "息息相关", "密不可分",
        "截然不同", "大相径庭", "天壤之别", "云泥之别", "判若两人", "脱胎换骨", "焕然一新", "耳目一新",
        "眼前一亮", "拍案叫绝", "赞不绝口", "叹为观止", "名副其实", "名不虚传", "货真价实", "物超所值",
        "物美价廉", "物尽其用", "人尽其才", "各司其职", "各显神通", "各抒己见", "集思广益", "群策群力",
        "齐心协力", "同舟共济", "守望相助", "患难与共", "肝胆相照", "志同道合", "情投意合", "一见如故",
        "相见恨晚", "宾至如归", "和蔼可亲", "平易近人", "彬彬有礼", "大方得体", "落落大方", "从容不迫",
        "不慌不忙", "不紧不慢", "泰然自若", "处变不惊", "临危不乱", "有条不紊", "井井有条", "条理清晰",
        "一丝不苟", "精打细算", "深思熟虑", "三思而后行", "慎之又慎", "防患未然", "居安思危", "有备无患",
        "亡羊补牢", "悬崖勒马", "迷途知返", "痛定思痛", "前车之鉴", "引以为戒", "举一反三", "触类旁通",
        "融会贯通", "温故知新", "学以致用", "厚积薄发", "博采众长", "取长补短", "扬长避短", "推陈出新",
        "别出心裁", "独具匠心", "独树一帜", "标新立异", "另辟蹊径", "异想天开", "天马行空", "妙手回春",
        "起死回生", "化险为夷", "转危为安", "峰回路转", "柳暗花明", "绝处逢生", "否极泰来", "苦尽甘来",
        "雨过天晴", "守得云开", "苦心孤诣", "兢兢业业", "任劳任怨", "埋头苦干", "废寝忘食", "夜以继日",
        "争分夺秒", "分秒必争", "马不停蹄", "快马加鞭", "迫不及待", "刻不容缓", "当务之急", "燃眉之急",
        "雪上加霜", "火上浇油", "画蛇添足", "多此一举", "弄巧成拙", "适得其反", "南辕北辙", "缘木求鱼",
        "刻舟求剑", "掩耳盗铃", "自欺欺人", "自作聪明", "自以为是", "固步自封", "墨守成规", "循规蹈矩",
        "按部就班", "照本宣科", "生搬硬套", "断章取义", "捕风捉影", "道听途说", "以讹传讹", "三人成虎",
        "空穴来风", "杞人忧天", "庸人自扰", "小题大做", "大惊小怪", "草木皆兵", "杯弓蛇影", "惊弓之鸟",
        "风声鹤唳", "提心吊胆", "心惊肉跳", "忐忑不安", "坐立不安", "心神不宁", "焦头烂额", "手忙脚乱",
        "措手不及", "猝不及防", "防不胜防", "进退两难", "左右为难", "举棋不定", "犹豫不决", "优柔寡断",
        "当机立断", "干脆利落", "雷厉风行", "斩钉截铁", "义无反顾", "一往无前", "勇往直前", "披荆斩棘",
        "乘风破浪", "逆流而上", "迎难而上", "知难而进", "知难而退", "急流勇退", "明哲保身", "置身事外",
        "袖手旁观", "隔岸观火", "落井下石", "趁火打劫", "过河拆桥", "忘恩负义", "恩将仇报", "以德报怨",
        "礼尚往来", "投桃报李", "滴水之恩", "涌泉相报", "饮水思源", "不忘初心", "砥砺前行", "行稳致远",
        "久久为功", "善始善终", "有始有终", "虎头蛇尾", "敷衍了事", "草草了事", "粗心大意", "丢三落四",
        "顾此失彼", "本末倒置", "舍本逐末", "拣了芝麻", "因小失大", "贪小便宜", "自讨苦吃", "咎由自取",
        "自作自受", "心甘情愿", "情非得已", "迫不得已", "身不由己", "言不由衷", "口是心非", "表里不一",
        "阳奉阴违", "虚情假意", "真心实意", "诚心诚意", "推心置腹", "坦诚相待", "光明磊落", "问心无愧",
        "心安理得", "理直气壮", "理所当然", "天经地义", "合情合理", "情理之中", "意料之外", "出乎意料",
        "喜出望外", "欣喜若狂", "心花怒放", "眉开眼笑", "乐不可支", "津津有味", "意犹未尽", "回味无穷",
        "流连忘返", "恋恋不舍", "依依不舍", "念念不忘", "耿耿于怀", "铭记于心", "刻骨铭心", "历历在目",
        "记忆犹新", "恍然大悟", "茅塞顿开", "醍醐灌顶", "如梦初醒", "大彻大悟", "百感交集", "五味杂陈",
        "一言为定", "一诺千金", "言而有信", "言行一致", "以身作则", "身体力行", "耳濡目染", "近朱者赤",
        // 经典俗语、谚语与歇后语前半句
        "百思不得其解", "既来之则安之", "眼不见为净", "打破砂锅问到底", "竹篮打水一场空", "偷鸡不成蚀把米",
        "姜太公钓鱼", "愿者上钩", "八仙过海", "各显其能", "三个臭皮匠", "顶个诸葛亮", "远亲不如近邻",
        "一分钱一分货", "好汉不吃眼前亏", "一物降一物", "船到桥头自然直", "吃一堑长一智", "无风不起浪",
        "一失足成千古恨", "百闻不如一见", "不打不相识", "机不可失", "时不再来", "留得青山在", "不怕没柴烧",
        "路遥知马力", "日久见人心", "塞翁失马", "焉知非福", "当局者迷", "旁观者清", "物以类聚", "人以群分",
        "天下没有免费的午餐", "事实胜于雄辩", "欲速则不达", "小不忍则乱大谋", "人无完人", "金无足赤",
        "知人知面不知心", "画虎画皮难画骨", "好记性不如烂笔头", "磨刀不误砍柴工", "早起的鸟儿有虫吃",
        "一寸光阴一寸金", "功夫不负有心人", "世上无难事", "只怕有心人", "千里之行始于足下", "冰冻三尺非一日之寒",
        "台上一分钟", "台下十年功", "活到老学到老", "家家有本难念的经", "清官难断家务事", "民以食为天",
        "病从口入", "祸从口出", "饭后百步走", "活到九十九", "瑞雪兆丰年", "一年之计在于春", "一日之计在于晨",
        "礼多人不怪", "伸手不打笑脸人", "多个朋友多条路", "在家靠父母", "出门靠朋友", "风水轮流转",
        "天无绝人之路", "车到山前必有路", "强扭的瓜不甜", "心急吃不了热豆腐", "巧妇难为无米之炊",
        "哑巴吃黄连", "有苦说不出", "泥菩萨过江", "自身难保", "肉包子打狗", "有去无回", "黄鼠狼给鸡拜年",
        "没安好心", "猪八戒照镜子", "里外不是人", "外甥打灯笼", "照旧", "小葱拌豆腐", "一清二白",
        "芝麻开花", "节节高", "丈二和尚", "摸不着头脑", "热锅上的蚂蚁", "团团转", "老虎屁股摸不得",
        "纸包不住火", "真金不怕火炼", "树大招风", "枪打出头鸟", "人怕出名猪怕壮", "兔子不吃窝边草",
        "瘦死的骆驼比马大", "羊毛出在羊身上", "站着说话不腰疼", "不当家不知柴米贵", "一朝被蛇咬",
        "十年怕井绳", "敬酒不吃吃罚酒", "吃着碗里看着锅里", "这山望着那山高", "搬起石头砸自己的脚",
        "解铃还须系铃人", "冤家宜解不宜结", "退一步海阔天空", "忍一时风平浪静", "话不投机半句多",
        "酒逢知己千杯少", "有缘千里来相会", "无缘对面不相逢", "英雄所见略同", "长江后浪推前浪",
        "青出于蓝而胜于蓝", "初生牛犊不怕虎", "姜还是老的辣", "天上不会掉馅饼", "天下无不散的筵席",
        "落叶归根", "入乡随俗", "客随主便", "先苦后甜", "先礼后兵", "软硬兼施", "恩威并施"
    ).distinct()

    private val IDIOMS_PINYIN_OVERRIDES: Map<String, String> = mapOf(
        "歪打正着" to "wai da zheng zhao",
        "未雨绸缪" to "wei yu chou mou",
        "一针见血" to "yi zhen jian xie",
        "量力而行" to "liang li er xing",
        "大相径庭" to "da xiang jing ting",
        "相得益彰" to "xiang de yi zhang",
        "相辅相成" to "xiang fu xiang cheng",
        "相提并论" to "xiang ti bing lun",
        "相见恨晚" to "xiang jian hen wan",
        "如梦初醒" to "ru meng chu xing",
        "塞翁失马" to "sai weng shi ma",
        "一物降一物" to "yi wu xiang yi wu",
        "吃一堑长一智" to "chi yi qian zhang yi zhi",
        "处变不惊" to "chu bian bu jing",
        "得不偿失" to "de bu chang shi",
        "一朝被蛇咬" to "yi zhao bei she yao",
        "解铃还须系铃人" to "jie ling hai xu xi ling ren",
        "博采众长" to "bo cai zhong chang",
        "取长补短" to "qu chang bu duan",
        "扬长避短" to "yang chang bi duan",
        "恰如其分" to "qia ru qi fen",
        "厚积薄发" to "hou ji bo fa",
        "乐不可支" to "le bu ke zhi",
        "曲高和寡" to "qu gao he gua",
        "否极泰来" to "pi ji tai lai",
        "力所能及" to "li suo neng ji",
        "得心应手" to "de xin ying shou",
        "称心如意" to "chen xin ru yi",
        "安土重迁" to "an tu zhong qian",
        "重整旗鼓" to "chong zheng qi gu",
        "差强人意" to "cha qiang ren yi",
        "自怨自艾" to "zi yuan zi yi",
        "模棱两可" to "mo leng liang ke",
        "参差不齐" to "cen ci bu qi",
        "好逸恶劳" to "hao yi wu lao",
        "长吁短叹" to "chang xu duan tan",
        "风声鹤唳" to "feng sheng he li",
        "三思而后行" to "san si er hou xing",
        "雷厉风行" to "lei li feng xing",
        "砥砺前行" to "di li qian xing",
        "行稳致远" to "xing wen zhi yuan",
        "言行一致" to "yan xing yi zhi",
        "身体力行" to "shen ti li xing",
        "千里之行始于足下" to "qian li zhi xing shi yu zu xia",
        "无动于衷" to "wu dong yu zhong",
        "言不由衷" to "yan bu you zhong",
        "情投意合" to "qing tou yi he",
        "一拍即合" to "yi pai ji he",
        "不谋而合" to "bu mou er he",
        "合情合理" to "he qing he li",
        "因地制宜" to "yin di zhi yi",
        "因材施教" to "yin cai shi jiao",
        "迫不得已" to "po bu de yi",
        "情非得已" to "qing fei de yi",
        "哭笑不得" to "ku xiao bu de",
        "一举两得" to "yi ju liang de",
        "心安理得" to "xin an li de",
        "势在必得" to "shi zai bi de",
        "适得其反" to "shi de qi fan",
        "守得云开" to "shou de yun kai",
        "老虎屁股摸不得" to "lao hu pi gu mo bu de",
        "丢三落四" to "diu san la si",
        "落落大方" to "luo luo da fang",
        "落井下石" to "luo jing xia shi",
        "落叶归根" to "luo ye gui gen",
        "水落石出" to "shui luo shi chu",
        "干脆利落" to "gan cui li luo",
        "埋头苦干" to "mai tou ku gan",
        "实话实说" to "shi hua shi shuo",
        "说一不二" to "shuo yi bu er",
        "没安好心" to "mei an hao xin",
        "不怕没柴烧" to "bu pa mei chai shao",
        "天下没有免费的午餐" to "tian xia mei you mian fei de wu can",
        "吃着碗里看着锅里" to "chi zhe wan li kan zhe guo li",
        "这山望着那山高" to "zhe shan wang zhe na shan gao",
        "站着说话不腰疼" to "zhan zhe shuo hua bu yao teng",
        "摸不着头脑" to "mo bu zhao tou nao",
        "还须" to "hai xu",
        "重来" to "chong lai"
    )

    private val DAILY_LIFE_WORDS: List<String> = listOf(
        // 外卖、美食与饮品
        "外卖小哥", "外卖红包", "拼单成功", "凑满减", "满减优惠", "免配送费", "准时宝", "备注一下",
        "不要香菜", "不要葱姜蒜", "少盐少油", "微辣就行", "中辣加麻", "特辣慎点", "冰美式", "热美式",
        "生椰拿铁", "厚乳拿铁", "燕麦拿铁", "桂花拿铁", "冰拿铁",
        "轻乳茶", "杨枝甘露", "多肉葡萄", "柠檬茶", "鸭屎香柠檬茶", "少冰三分糖", "去冰不另外加糖",
        "烤冷面", "螺蛳粉", "酸菜鱼", "毛血旺", "小龙虾", "蒜蓉小龙虾", "十三香小龙虾", "潮汕牛肉火锅",
        "重庆老火锅", "成都串串香", "东北烧烤", "淄博烧烤", "猪脚饭", "黄焖鸡米饭", "沙县小吃", "兰州拉面",
        "陕西肉夹馍", "油泼面", "热干面", "肠粉", "生煎包", "小笼包", "灌汤包", "煎饼果子", "手抓饼",
        "关东煮", "关东煮汤", "寿喜锅", "部队锅", "石锅拌饭", "轻食沙拉", "鸡胸肉沙拉", "减脂餐", "空气炸锅",
        // 快递、购物与支付
        "快递驿站", "菜鸟驿站", "丰巢快递柜", "取件码", "顺丰包邮", "京东自营", "次日达", "当日达",
        "极速退款", "七天无理由", "运费险", "价保申请", "凑单退货", "直播间下单", "扫码点餐", "扫一扫",
        "付款码", "收款码", "亲情卡", "免密支付", "花呗分期", "信用卡还款", "电子发票", "发票抬头",
        "纳税人识别号", "纸质发票", "报销凭证", "消费明细", "账单分期", "会员自动续费", "取消自动续费",
        // 出行、交通与新能源
        "新能源车", "纯电车", "插电混动", "增程式", "充电桩", "快充站", "超充站", "换电站", "续航里程",
        "表显续航", "胎压监测", "行车记录仪", "高德地图", "百度地图", "高速服务区", "高速免费", "拥堵路段",
        "限行尾号", "违章查询", "停车缴费", "地下车库", "机械车位", "代驾司机", "网约车", "顺风车",
        "拼车出行", "高铁站", "候车大厅", "检票口", "二等座", "一等座", "商务座", "改签车票", "候补购票",
        "登机牌", "值机柜台", "自助值机", "托运行李", "随身行李", "安检口", "登机口", "航班延误",
        "机场大巴", "地铁换乘", "首末班车", "乘车码", "共享单车", "共享充电宝", "酒店入住", "延迟退房",
        "民宿预订", "景区预约", "免签入境", "落地签", "电子护照",
        // 家居、家电与生活琐事
        "扫地机器人", "洗地机", "洗碗机", "烘干机", "洗烘一体机", "除湿机", "加湿器", "空气净化器",
        "净水器", "滤芯更换", "智能门锁", "指纹解锁", "人脸识别门锁", "智能音箱", "电动牙刷", "冲牙器",
        "筋膜枪", "电热毯", "水暖毯", "暖风机", "踢脚线取暖器", "循环扇", "投影仪", "降噪耳机",
        "蓝牙耳机", "无线充", "磁吸充电宝", "氮化镓充电头", "快充线", "扩展坞", "机械键盘", "人体工学椅",
        "升降桌", "护眼台灯", "物业费", "水电燃气费", "燃气表", "宽带续费", "千兆宽带", "路由器重启",
        "光猫桥接", "断舍离", "收纳箱", "真空压缩袋", "家政保洁", "上门维修", "疏通管道", "垃圾分类",
        // 医疗、健康与政务
        "医保卡", "电子医保凭证", "医保统筹", "个人账户", "挂号费", "网上预约挂号", "专家号", "普通号",
        "门诊病历", "检查报告", "体检报告", "血常规", "核磁共振", "彩超检查", "胃肠镜", "无痛胃镜",
        "洗牙", "补牙", "根管治疗", "智齿发炎", "拔智齿", "近视手术", "配眼镜", "隐形眼镜", "日抛美瞳",
        "布洛芬", "对乙酰氨基酚", "蒙脱石散", "益生菌", "维生素", "褪黑素", "鱼油", "辅酶",
        "社保公积金", "五险一金", "公积金提取", "租房提取", "个税专项附加扣除", "年度汇算清缴", "居住证",
        "身份证换领", "户口本", "无犯罪记录证明", "社保证明", "公积金贷款", "商业贷款", "提前还贷",
        // 职场办公与协作高频
        "排班表", "考勤打卡", "外勤打卡", "补卡申请", "调休申请", "年假余额", "病假条", "请假审批",
        "报销单", "差旅报销", "团建活动", "入职手续", "转正答辩", "绩效考核", "年终奖", "调薪申请",
        "周报模板", "日报汇总", "月度复盘", "季度总结", "复盘会议", "项目立项", "需求评审", "技术评审",
        "设计评审", "用例评审", "排期确认", "里程碑节点", "风险评估", "阻塞项", "待办清单", "优先级排序",
        "对齐一下", "同步一下", "拉个群", "拉个会", "约个会议室", "发个会议邀请", "共享屏幕", "远程协作",
        "在线文档", "飞书文档", "腾讯文档", "金山文档", "思维导图", "流程图", "原型图", "交互稿",
        "视觉稿", "切图标注", "接口文档", "联调测试", "冒烟测试", "回归测试", "压力测试", "兼容性测试",
        "灰度发布", "全量发布", "版本回滚", "线上故障", "紧急修复", "热更新", "监控告警", "日志排查",
        "性能优化", "内存泄漏", "冷启动耗时", "包体瘦身", "代码评审", "合并请求", "分支冲突", "持续集成",
        "自动化构建", "签名校验", "交付验收", "客户反馈", "工单处理", "售后支持", "商务对接", "合同盖章",
        "电子签章", "保密协议", "对公转账", "回款进度", "发个定位", "发你微信", "稍后回复", "收到请回复",
        "辛苦确认一下", "麻烦帮忙看一下", "感谢支持配合", "按计划推进", "目前进展顺利", "待进一步确认",
        // 家庭、教育与日常社交
        "家长群", "接送孩子", "课后托管", "兴趣班", "寒暑假", "期中考试", "期末考试", "志愿填报",
        "考研复试", "公务员考试", "事业编", "教师资格证", "驾照考试", "科目二", "科目三", "体检表",
        "搬家公司", "租房合同", "押一付三", "中介费", "房东直租", "合租室友", "宠物医院", "猫粮狗粮",
        "驱虫疫苗", "绝育手术", "猫砂盆", "自动喂食器", "健身房", "私教课", "普拉提", "羽毛球馆",
        "夜跑打卡", "露营装备", "天幕帐篷", "剧本杀", "密室逃脱", "演唱会门票", "抢票攻略", "候补成功",
        "周末聚餐", "同学聚会", "生日快乐", "新年快乐", "万事如意", "身体健康", "平安喜乐", "一路顺风",
        "注意保暖", "多喝热水", "早点休息", "别熬夜了", "路上注意安全", "到了说一声"
    ).filter { it.isNotEmpty() && LocalHanziPinyinConverter.isPureHanzi(it) }.distinct()

    private val DAILY_LIFE_PINYIN_OVERRIDES: Map<String, String> = mapOf(
        "重庆老火锅" to "chong qing lao huo guo",
        "行车记录仪" to "xing che ji lu yi",
        "限行尾号" to "xian xing wei hao",
        "银行卡" to "yin hang ka",
        "调休申请" to "tiao xiu shen qing",
        "调薪申请" to "tiao xin shen qing",
        "联调测试" to "lian tiao ce shi",
        "差旅报销" to "chai lv bao xiao",
        "出差报销" to "chu chai bao xiao",
        "核磁共振" to "he ci gong zhen",
        "血常规" to "xue chang gui",
        "解耦" to "jie ou",
        "单双号" to "dan shuang hao",
        "发个定位" to "fa ge ding wei",
        "落地签" to "luo di qian",
        "免签入境" to "mian qian ru jing",
        "路由器重启" to "lu you qi chong qi",
        "重做" to "chong zuo",
        "还贷" to "huan dai",
        "提前还贷" to "ti qian huan dai",
        "信用卡还款" to "xin yong ka huan kuan",
        "长辈" to "zhang bei",
        "少冰三分糖" to "shao bing san fen tang",
        "少盐少油" to "shao yan shao you",
        "省心" to "sheng xin",
        "螺蛳粉" to "luo si fen",
        "龟苓膏" to "gui ling gao",
        "参保" to "can bao"
    )

    private val SLANG_TRENDS_WORDS: List<String> = listOf(
        // 当代生活态度与情绪表达
        "情绪价值", "松弛感", "班味", "去班味", "班味很重", "显眼包", "哈基米", "特种兵旅游",
        "搭子文化", "饭搭子", "运动搭子", "旅游搭子", "游戏搭子", "学习搭子", "聊天搭子", "精神内耗",
        "停止内耗", "电子榨菜", "赛博养生", "脆皮年轻人", "脆皮大学生", "多巴胺穿搭", "美拉德风",
        "城市漫步", "主打一个", "主打真诚", "尊嘟假嘟", "遥遥领先", "泼天富贵", "双向奔赴", "纯爱战神",
        "恋爱脑", "清醒独立", "社恐", "社牛", "社交悍匪", "轻度社恐", "破防了", "直接破防", "真香定律",
        "大型真香现场", "一键三连", "下次一定", "绝绝子", "摸鱼划水", "带薪摸鱼", "精神股东", "冤大头",
        "大冤种", "雪糕刺客", "水果刺客", "文具刺客", "性价比拉满", "性价比之王", "闭眼冲", "可以闭眼入",
        "踩雷了", "避雷指南", "避坑攻略", "拔草", "种草", "疯狂种草", "安利一下", "强烈安利", "天花板",
        "行业天花板", "氛围感", "氛围感拉满", "高级感", "仪式感", "边界感", "钝感力", "配得感", "主体性",
        "微醺", "微醺感", "早八人", "打工人", "打工魂", "熬夜党", "夜猫子", "低精力人群", "高敏感人群",
        "信息茧房", "注意力经济", "长期主义", "延迟满足", "即时满足", "正反馈", "负反馈", "心流状态",
        "进入心流", "能量守恒", "精力管理", "时间黑洞", "数字游民", "斜杠青年", "副业刚需", "知识付费",
        "消费降级", "消费升级", "反向消费", "理性消费", "平替", "大牌平替", "国货之光", "宝藏店铺",
        "宝藏软件", "神仙颜值", "神仙配色", "颜值在线", "质感拉满", "细节控", "强迫症福音", "治愈系",
        "解压神器", "懒人福音", "手残党", "手残党友好", "新手友好", "零门槛", "保姆级教程", "喂饭级教程",
        "干货满满", "全是干货", "码住", "先马后看", "收藏吃灰", "已阅", "收到收到", "冲冲冲", "稳稳的",
        "稳如老狗", "太稳了", "离谱", "离大谱", "太抽象了", "好抽象", "抽象艺术", "整活", "整大活",
        "整活大师", "有内味了", "对味了", "格局打开", "瞬间通透", "人间清醒", "真实写照", "太真实了",
        "过于真实", "精准踩点", "精准拿捏", "狠狠拿捏", "轻松拿捏", "拿捏住了", "优雅永不过时",
        "含金量还在上升", "后劲太大", "上头了", "彻底上头", "越看越上头", "停不下来", "根本停不下来",
        "笑不活了", "笑死我了", "绷不住了", "彻底绷不住", "泪目", "直接泪目", "破大防", "狠狠共情了",
        "狠狠心动", "一眼万年", "梦中情机", "梦中情房", "梦中情车", "水桶机", "钉子户", "等等党",
        "等等党永远不亏", "早买早享受", "晚买享折扣", "首发入手", "真香警告", "劝退", "瞬间劝退",
        "好家伙", "好家伙直接好家伙", "直呼内行", "专业对口", "梦幻联动", "双厨狂喜", "爷青回",
        "血脉觉醒", "有被笑到", "有被暖到", "被治愈到了",
        "今天也是元气满满", "元气满满", "能量满满", "满血复活", "电量告急", "电量不足", "需要充电",
        "躺平", "仰卧起坐", "摆烂", "间歇性努力", "持续性摸鱼", "内卷", "反内卷", "卷不动了",
        "卷王", "卷起来了", "太卷了", "画大饼", "吃大饼", "甩锅", "背锅", "接盘", "接锅", "踢皮球",
        "草台班子", "世界是个草台班子", "降本增效", "赋能", "抓手", "闭环", "底层逻辑", "顶层设计",
        "颗粒度", "对齐颗粒度", "拉齐认知", "打通链路", "沉淀方法论", "组合拳", "差异化优势", "护城河",
        "痛点", "爽点", "痒点", "核心竞争力", "增长飞轮", "破圈", "出圈", "爆款", "流量密码",
        "起号", "涨粉", "掉粉", "限流", "推流", "完播率", "互动率", "评论区见", "置顶评论", "热评第一",
        "课代表", "省流版", "太长不看", "划重点", "划重点了", "盲猜", "盲猜一波", "预言家", "神预言",
        "实锤", "反转了", "两极反转", "吃瓜", "吃瓜群众", "理性吃瓜", "前排围观", "前排吃瓜", "打卡成功",
        // AI、大模型与极客社区热词
        "大模型", "大语言模型", "多模态", "多模态大模型", "智能体", "具身智能", "人形机器人", "端侧模型",
        "端侧推理", "本地部署", "私有化部署", "开源社区", "开源生态", "提示词", "提示词工程", "系统提示词",
        "上下文窗口", "思维链", "深度思考", "工具调用", "函数调用", "知识库", "检索增强生成", "向量数据库",
        "语义检索", "微调", "量化压缩", "蒸馏模型", "算力集群", "推理加速", "首字延迟", "吞吐量",
        "工作流", "自动化工作流", "多智能体", "协同编排", "代码补全", "智能编程", "自然语言交互",
        "语音转文字", "实时听写", "离线语音识别", "端侧语音", "语义润色", "上下文感知", "隐私优先",
        "零数据上传", "纯本地运行", "双拼输入", "小鹤双拼", "雾凇拼音", "十四键双拼", "全拼整句",
        "九键拼音", "中英混输", "词库挂载", "细胞词库", "八元组语法模型", "整句输入", "模糊音",
        "简拼", "云输入", "本地词库", "离线可用", "丝滑流畅", "跟手度", "误触率", "盲打体验"
    ).filter { it.isNotEmpty() && LocalHanziPinyinConverter.isPureHanzi(it) }.distinct()

    private val SLANG_TRENDS_PINYIN_OVERRIDES: Map<String, String> = mapOf(
        "班味很重" to "ban wei hen zhong",
        "降本增效" to "jiang ben zeng xiao",
        "差异化优势" to "cha yi hua you shi",
        "重度" to "zhong du",
        "重复" to "chong fu",
        "划重点" to "hua zhong dian",
        "划重点了" to "hua zhong dian le",
        "摸鱼划水" to "mo yu hua shui",
        "长句" to "chang ju",
        "长期主义" to "chang qi zhu yi",
        "太长不看" to "tai chang bu kan",
        "生长" to "sheng zhang",
        "涨粉" to "zhang fen",
        "行家" to "hang jia",
        "行业天花板" to "hang ye tian hua ban",
        "直呼内行" to "zhi hu nei hang",
        "省流版" to "sheng liu ban",
        "调优" to "tiao you",
        "微调" to "wei tiao",
        "解惑" to "jie huo",
        "解压神器" to "jie ya shen qi",
        "电量告急" to "dian liang gao ji",
        "含金量还在上升" to "han jin liang hai zai shang sheng",
        "吞吐量" to "tun tu liang",
        "能量守恒" to "neng liang shou heng",
        "能量满满" to "neng liang man man",
        "乐子" to "le zi",
        "血脉" to "xue mai",
        "满血复活" to "man xue fu huo",
        "传神" to "chuan shen",
        "传唱" to "chuan chang",
        "弹幕" to "dan mu",
        "给力" to "gei li",
        "还行" to "hai xing",
        "重塑" to "chong su"
    )

    private val ALL_PACKS: List<CuratedLexiconPackSpec> = listOf(
        CuratedLexiconPackSpec(
            id = PACK_ID_IDIOMS,
            displayName = "成语俗语与歇后语",
            subtitle = "精选高频四字成语、俗语谚语与常见歇后语，补齐精简词库长语块",
            defaultWeight = 1200,
            words = IDIOMS_WORDS,
            explicitPinyinOverrides = IDIOMS_PINYIN_OVERRIDES
        ),
        CuratedLexiconPackSpec(
            id = PACK_ID_DAILY_LIFE,
            displayName = "日常生活与职场高频",
            subtitle = "覆盖外卖美食、快递出行、新能源、居家医疗与互联网职场协作热词",
            defaultWeight = 1200,
            words = DAILY_LIFE_WORDS,
            explicitPinyinOverrides = DAILY_LIFE_PINYIN_OVERRIDES
        ),
        CuratedLexiconPackSpec(
            id = PACK_ID_SLANG_TRENDS,
            displayName = "当代流行语与社交热词",
            subtitle = "精选现代口语、情绪表达、社交梗与 AI 大模型高频词汇，零隐私纯中文",
            defaultWeight = 1200,
            words = SLANG_TRENDS_WORDS,
            explicitPinyinOverrides = SLANG_TRENDS_PINYIN_OVERRIDES
        )
    )
}
