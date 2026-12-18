#!/usr/bin/env python3
"""Build and validate the TypeNeo Engine v2 7-Axis Commercial Eval Corpus (`seed_cases.jsonl`).

Generates 245 curated + synthetic high-signal cases (35 per axis x 7 axes) with every
26-key exact Xiaohe and 14-key merged dual-letter code programmatically generated and
cross-verified against `Flypy14KeyHelper.kt` and `8105.dict.yaml`.

Usage:
  python scripts/eval_suite_v2/build_eval_corpus.py --build
  python scripts/eval_suite_v2/build_eval_corpus.py --validate scripts/eval_suite_v2/seed_cases.jsonl
"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import sys
from typing import Dict, List, Optional, Sequence, Tuple

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from eval_suite_v2.schema import (
        ALL_AXES,
        AXIS_AFTER_CURSOR,
        AXIS_DAILY_CHAT,
        AXIS_ENTITIES_HOTWORDS,
        AXIS_FORMAL_WORK,
        AXIS_MULTI_TURN_REPLAY,
        AXIS_NOISY_FUZZY,
        AXIS_TECH_MIXED,
        EvalCase,
        FLYPY14_ADJACENT,
        XiaoheCodec,
        load_cases_jsonl,
        save_cases_jsonl,
    )
else:
    from .schema import (
        ALL_AXES,
        AXIS_AFTER_CURSOR,
        AXIS_DAILY_CHAT,
        AXIS_ENTITIES_HOTWORDS,
        AXIS_FORMAL_WORK,
        AXIS_MULTI_TURN_REPLAY,
        AXIS_NOISY_FUZZY,
        AXIS_TECH_MIXED,
        EvalCase,
        FLYPY14_ADJACENT,
        XiaoheCodec,
        load_cases_jsonl,
        save_cases_jsonl,
    )

DEFAULT_OUTPUT = Path(__file__).resolve().parent / "seed_cases.jsonl"

# ---------------------------------------------------------------------------
# Curated High-Signal 7-Axis Specifications (35 cases per axis = 245 cases)
# ---------------------------------------------------------------------------

# Format: (subtag, gold, pinyin, prefix_context, app_package, notes)
_AXIS1_DAILY_CHAT: List[Tuple[str, str, str, str, str, str]] = [
    # 13 previously-missed temporary 2-char combos (from deep analysis audit)
    ("oral_2char_combo", "房吗", "fang ma", "你今天要退", "com.tencent.mm", "Previously missed by pairFallbackEnabled=false"),
    ("oral_2char_combo", "您我", "nin wo", "请问", "com.tencent.mm", "Previously missed 2-char combo"),
    ("oral_2char_combo", "的挺", "de ting", "这家店味道做", "com.tencent.mm", "Previously missed 2-char combo"),
    ("oral_2char_combo", "她呀", "ta ya", "你说的是", "com.tencent.mm", "Previously missed 2-char combo"),
    ("oral_2char_combo", "进一", "jin yi", "咱们先往里面", "com.tencent.mm", "Previously missed sentence-head pair"),
    ("oral_2char_combo", "的地", "de di", "他跑得飞快慢慢", "com.tencent.mm", "Previously missed de/di pair"),
    ("oral_2char_combo", "恭王", "gong wang", "下午打算去", "com.tencent.mm", "Previously missed POI head pair"),
    ("oral_2char_combo", "请结", "qing jie", "服务员你好", "com.tencent.mm", "Previously missed sentence-head pair"),
    ("oral_2char_combo", "北新", "bei xin", "地铁坐到", "com.tencent.mm", "Previously missed station head pair"),
    ("oral_2char_combo", "和群", "he qun", "他平时不太", "com.tencent.mm", "Previously missed 2-char pair"),
    ("oral_2char_combo", "都什", "dou shen", "这都几点了你", "com.tencent.mm", "Previously missed colloquial head"),
    ("oral_2char_combo", "的省", "de sheng", "能省一点是一点真", "com.tencent.mm", "Previously missed 2-char combo"),
    ("oral_2char_combo", "的方", "de fang", "有没有更简单", "com.tencent.mm", "Previously missed 2-char combo"),
    # 7 oral_guard spoken pronoun+verb & particle collision guards
    ("oral_guard", "他挑", "ta tiao", "苹果都是", "com.tencent.mm", "oral_guard collision vs 牙龈"),
    ("oral_guard", "开心地", "kai xin de", "小朋友们", "com.tencent.mm", "oral_guard adverbial de/di"),
    ("oral_guard", "笑了", "xiao le", "听完这个段子大家都", "com.tencent.mm", "oral_guard vs 小了"),
    ("oral_guard", "我说", "wo shuo", "刚才", "com.tencent.mm", "oral_guard high-freq pronoun+verb"),
    ("oral_guard", "你看", "ni kan", "快过来", "com.tencent.mm", "oral_guard high-freq pronoun+verb"),
    ("oral_guard", "她买", "ta mai", "这杯奶茶是", "com.tencent.mm", "oral_guard high-freq pronoun+verb"),
    ("oral_guard", "你发", "ni fa", "定位到了吗", "com.tencent.mm", "oral_guard high-freq pronoun+verb"),
    # 15 colloquial WeChat / social chat sentences & sentence-final particles
    ("colloquial_particle", "具体发行时间你还记得呀", "ju ti fa xing shi jian ni hai ji de ya", "这首歌我挺喜欢的，", "com.tencent.mm", "Audit failure: 记得呀 vs 记得通"),
    ("colloquial_chat", "今天晚上吃什么好呢", "jin tian wan shang chi shen me hao ne", "下班了，", "com.tencent.mm", "Daily chat question"),
    ("colloquial_chat", "我一会儿就到了别急啊", "wo yi hui er jiu dao le bie ji a", "堵车了，", "com.tencent.mm", "Erhua + colloquial particle"),
    ("colloquial_chat", "你发给我的那个链接打不开啦", "ni fa gei wo de na ge lian jie da bu kai la", "", "com.tencent.mm", "Long colloquial chat"),
    ("colloquial_chat", "周末要不要一起出去逛街呀", "zhou mo yao bu yao yi qi chu qu guang jie ya", "好久没见面了，", "com.tencent.mm", "Social invitation"),
    ("colloquial_chat", "这件衣服穿起来还挺显瘦的呢", "zhe jian yi fu chuan qi lai hai ting xian shou de ne", "试了一下，", "com.xingin.xhs", "Social shopping review"),
    ("colloquial_chat", "刚才不小心点错了不好意思哈", "gang cai bu xiao xin dian cuo le bu hao yi si ha", "", "com.tencent.mm", "Colloquial apology"),
    ("colloquial_chat", "行吧那就按你说的办呗", "xing ba na jiu an ni shuo de ban bei", "", "com.tencent.mm", "Colloquial agreement"),
    ("colloquial_slang", "太离谱了这价格直接翻倍了", "tai li pu le zhe jia ge zhi jie fan bei le", "刚看了一眼，", "com.tencent.mm", "Modern slang"),
    ("colloquial_chat", "你帮我看看这个颜色怎么样", "ni bang wo kan kan zhe ge yan se zen me yang", "发图给你了，", "com.tencent.mm", "Everyday question"),
    ("colloquial_chat", "明天早上八点记得叫我起床哦", "ming tian zao shang ba dian ji de jiao wo qi chuang o", "我先睡了，", "com.tencent.mm", "Daily reminder"),
    ("colloquial_chat", "没关系慢慢来不着急的", "mei guan xi man man lai bu zhao ji de", "别紧张，", "com.tencent.mm", "Reassurance"),
    ("colloquial_chat", "刚下班累死了先躺一会儿", "gang xia ban lei si le xian tang yi hui er", "", "com.tencent.mm", "Casual chat"),
    ("colloquial_slang", "哈哈笑死我了这个梗太真实了", "ha ha xiao si wo le zhe ge geng tai zhen shi le", "", "com.tencent.mm", "Internet slang"),
    ("colloquial_chat", "我们晚点再语音聊一下吧", "wo men wan dian zai yu yin liao yi xia ba", "现在不太方便，", "com.tencent.mm", "Voice chat follow-up"),
]

_AXIS2_FORMAL_WORK: List[Tuple[str, str, str, str, str, str]] = [
    # 5 signature left-to-right myopia & domain traps from deep analysis audit
    ("left_to_right_myopia", "商旅酒店", "shang lv jiu dian", "推荐您去北京都季", "com.ctrip.android", "Audit trap: UGlCJQDm -> 商旅酒店 vs 长老酒店"),
    ("left_to_right_myopia", "故宫得游玩几个小时呢", "gu gong dei you wan ji ge xiao shi ne", "明天去北京，", "com.tencent.mm", "Audit trap: 故宫得 vs 故宫的"),
    ("left_to_right_myopia", "华北等奶牛主产区", "hua bei deng nai niu zhu chan qu", "黄淮海等苜蓿优势种植产区和东北、西北、", "com.wps.moffice", "Audit trap: 奶牛主 vs 白内助"),
    ("domain_coherence", "车用固态电池", "che yong gu tai dian chi", "汽车软件、数据治理及应用、汽车人工智能、", "com.wps.moffice", "Audit trap: 车用 vs 传统"),
    ("domain_coherence", "你知道这里几点能进入参观吗", "ni zhi dao zhe li ji dian neng jin ru can guan ma", "是的，成人：20元;学生:5元，", "com.tencent.mm", "Audit trap: 参观 vs 餐馆"),
    # 30 formal news / policy / workplace / legal / finance sentences & clauses
    ("workplace_email", "请各位同事于本周五前提交季度总结报告", "qing ge wei tong shi yu ben zhou wu qian ti jiao ji du zong jie bao gao", "各位好：", "com.alibaba.android.rimet", "Workplace notice"),
    ("workplace_ops", "本次系统升级预计持续两小时请提前做好数据备份", "ben ci xi tong sheng ji yu ji chi xu liang xiao shi qing ti qian zuo hao shu ju bei fen", "通知：", "com.alibaba.android.rimet", "Ops maintenance"),
    ("policy_formal", "关于进一步优化营商环境的若干实施意见", "guan yu jin yi bu you hua ying shang huan jing de ruo gan shi shi yi jian", "", "com.wps.moffice", "Policy title"),
    ("legal_contract", "经双方友好协商决定正式签署战略合作协议", "jing shuang fang you hao xie shang jue ding zheng shi qian shu zhan lve he zuo xie yi", "", "com.wps.moffice", "Legal clause"),
    ("workplace_minutes", "现将项目验收评审会议纪要发送给大家查阅", "xian jiang xiang mu yan shou ping shen hui yi ji yao fa song gei da jia cha yue", "大家好，", "com.ss.android.lark", "Meeting minutes"),
    ("news_transport", "受极端天气影响部分高铁列车可能出现晚点", "shou ji duan tian qi ying xiang bu fen gao tie lie che ke neng chu xian wan dian", "铁路部门提示，", "com.sina.weibo", "News bulletin"),
    ("finance_work", "请财务部门核对本季度报销单据并尽快安排打款", "qing cai wu bu men he dui ben ji du bao xiao dan ju bing jin kuai an pai da kuan", "", "com.ss.android.lark", "Finance workflow"),
    ("workplace_org", "公司决定成立专项工作小组统筹推进产品迭代", "gong si jue ding cheng li zhuan xiang gong zuo xiao zu tong chou tui jin chan pin die dai", "", "com.ss.android.lark", "Org announcement"),
    ("tech_proposal", "该方案兼顾安全性与兼容性具备良好的落地可行性", "gai fang an jian gu an quan xing yu jian rong xing ju bei liang hao de luo di ke xing xing", "经评估，", "com.wps.moffice", "Design review"),
    ("workplace_kpi", "建议在下次周会上重点讨论核心指标的达标情况", "jian yi zai xia ci zhou hui shang zhong dian tao lun he xin zhi biao de da biao qing kuang", "", "com.ss.android.lark", "KPI review"),
    ("news_economy", "我国新能源汽车产销量连续多年位居全球首位", "wo guo xin neng yuan qi che chan xiao liang lian xu duo nian wei ju quan qiu shou wei", "数据显示，", "com.wps.moffice", "Economic news"),
    ("formal_audit", "请严格按照合规流程完成合同归档和印章审批", "qing yan ge an zhao he gui liu cheng wan cheng he tong gui dang he yin zhang shen pi", "", "com.alibaba.android.rimet", "Compliance process"),
    ("formal_edu", "高校应加强基础学科拔尖创新人才培养体系建设", "gao xiao ying jia qiang ji chu xue ke ba jian chuang xin ren cai pei yang ti xi jian she", "", "com.wps.moffice", "Education news"),
    ("formal_health", "医院将持续优化门诊预约挂号流程减少患者候诊时间", "yi yuan jiang chi xu you hua men zhen yu yue gua hao liu cheng jian shao huan zhe hou zhen shi jian", "", "com.wps.moffice", "Healthcare notice"),
    ("formal_supply", "供应链团队正在协调核心元器件的产能调配工作", "gong ying lian tuan dui zheng zai xie tiao he xin yuan qi jian de chan neng tiao pei gong zuo", "", "com.ss.android.lark", "Supply chain"),
    ("formal_security", "严禁在未经授权的终端设备上传输敏感业务数据", "yan jin zai wei jing shou quan de zhong duan she bei shang chuan shu min gan ye wu shu ju", "安全规范：", "com.ss.android.lark", "Security policy"),
    ("formal_legal", "知识产权保护力度不断增强市场创新活力充分释放", "zhi shi chan quan bao hu li du bu duan zeng qiang shi chang chuang xin huo li chong fen shi fang", "", "com.wps.moffice", "Legal news"),
    ("formal_hr", "人力资源部将于下周开展新员工入职培训课程", "ren li zi yuan bu jiang yu xia zhou kai zhan xin yuan gong ru zhi pei xun ke cheng", "", "com.alibaba.android.rimet", "HR announcement"),
    ("formal_finance", "上市公司应当及时准确完整地履行信息披露义务", "shang shi gong si ying dang ji shi zhun que wan zheng di lv xing xin xi pi lu yi wu", "", "com.wps.moffice", "Securities regulation"),
    ("formal_project", "目前研发进度符合预期预计月底前完成全量灰度发布", "mu qian yan fa jin du fu he yu qi yu ji yue di qian wan cheng quan liang hui du fa bu", "", "com.ss.android.lark", "Release status"),
    ("formal_climate", "推动绿色低碳转型是实现高质量发展的必由之路", "tui dong lv se di tan zhuan xing shi shi xian gao zhi liang fa zhan de bi you zhi lu", "", "com.wps.moffice", "Policy report"),
    ("formal_customer", "客户满意度调研结果显示售后服务响应速度显著提升", "ke hu man yi du diao yan jie guo xian shi shou hou fu wu xiang ying su du xian zhu ti sheng", "", "com.ss.android.lark", "Customer report"),
    ("formal_qa", "质量保障团队已完成全部回归测试用例的自动化验收", "zhi liang bao zhang tuan dui yi wan cheng quan bu hui gui ce shi yong li de zi dong hua yan shou", "", "com.ss.android.lark", "QA sign-off"),
    ("formal_budget", "请各业务线结合年度经营目标重新测算下半年预算", "qing ge ye wu xian jie he nian du jing ying mu biao chong xin ce suan xia ban nian yu suan", "", "com.alibaba.android.rimet", "Budget review"),
    ("formal_logistics", "跨境电商物流效率提升显著缩短了海外仓履约周期", "kua jing dian shang wu liu xiao lv ti sheng xian zhu suo duan le hai wai cang lv yue zhou qi", "", "com.wps.moffice", "Commerce news"),
    ("formal_bank", "央行宣布下调金融机构存款准备金率以保持流动性充裕", "yang hang xuan bu xia tiao jin rong ji gou cun kuan zhun bei jin lv yi bao chi liu dong xing chong yu", "", "com.wps.moffice", "Macro finance"),
    ("formal_law", "法院依法驳回原告全部诉讼请求并维持一审判决", "fa yuan yi fa bo hui yuan gao quan bu su song qing qiu bing wei chi yi shen pan jue", "", "com.wps.moffice", "Judicial report"),
    ("formal_research", "研究团队在低温超导材料领域取得了突破性进展", "yan jiu tuan dui zai di wen chao dao cai liao ling yu qu de le tu po xing jin zhan", "", "com.wps.moffice", "Science news"),
    ("formal_agri", "各地抢抓农时扎实推进春季田间管理与病虫害防治", "ge di qiang zhua nong shi zha shi tui jin chun ji tian jian guan li yu bing chong hai fang zhi", "", "com.wps.moffice", "Agriculture news"),
    ("formal_meeting", "请提前熟悉会议议程并准备好本部门的汇报材料", "qing ti qian shu xi hui yi yi cheng bing zhun bei hao ben bu men de hui bao cai liao", "", "com.ss.android.lark", "Meeting prep"),
]

_AXIS3_TECH_MIXED: List[Tuple[str, str, str, str, str, str]] = [
    # 25 mixed CN-EN & alphanumeric tech/AI phrases
    ("mixed_ai", "打开DeepSeek问一下", "da kai deepseek wen yi xia", "这个问题太复杂了，", "com.tencent.mm", "AI brand mixed"),
    ("mixed_dev", "用Cursor写PR", "yong cursor xie pr", "今天下午", "com.ss.android.lark", "Dev workflow mixed"),
    ("mixed_alnum", "部署Qwen3.5模型", "bu shu qwen3.5 mo xing", "本地端侧", "com.github.android", "Alphanumeric model version"),
    ("mixed_daily", "连一下WiFi密码", "lian yi xia wifi mi ma", "请问店里", "com.tencent.mm", "Everyday WiFi mixed"),
    ("mixed_video", "去B站看教程", "qu b zhan kan jiao cheng", "不会的话", "com.tencent.mm", "B站 mixed CN-EN"),
    ("mixed_office", "导出PDF文件", "dao chu pdf wen jian", "请把简历", "com.ss.android.lark", "PDF acronym mixed"),
    ("mixed_dev", "提交GitHub代码", "ti jiao github dai ma", "改完记得", "com.github.android", "GitHub mixed"),
    ("mixed_mobile", "修复Android内存泄漏", "xiu fu android nei cun xie lou", "这个版本重点", "com.github.android", "Android dev"),
    ("mixed_native", "配置NDK编译参数", "pei zhi ndk bian yi can shu", "升级之后重新", "com.github.android", "NDK C++ dev"),
    ("mixed_backend", "调用API接口", "diao yong api jie kou", "超时重试时", "com.github.android", "API mixed"),
    ("mixed_data", "查看JSON格式日志", "cha kan json ge shi ri zhi", "先抓包", "com.github.android", "JSON mixed"),
    ("mixed_cn_en", "买件T恤衫", "mai jian t xu shan", "夏天到了想", "com.taobao.taobao", "T恤衫 cn_en"),
    ("mixed_cn_en", "去医院拍X光片", "qu yi yuan pai x guang pian", "扭到脚了得", "com.tencent.mm", "X光片 cn_en"),
    ("mixed_mobile", "升级iOS系统", "sheng ji ios xi tong", "昨晚刚", "com.tencent.mm", "iOS mixed"),
    ("mixed_dev", "用Python跑脚本", "yong python pao jiao ben", "清洗数据直接", "com.github.android", "Python mixed"),
    ("mixed_ai", "检查GPU显存占用", "jian cha gpu xian cun zhan yong", "训练前先", "com.github.android", "GPU mixed"),
    ("mixed_dev", "写一个Kotlin单元测试", "xie yi ge kotlin dan yuan ce shi", "补完逻辑后", "com.github.android", "Kotlin mixed"),
    ("mixed_ai", "接入MCP服务", "jie ru mcp fu wu", "新工具直接", "com.github.android", "MCP protocol"),
    ("mixed_ai", "优化LLM推理延迟", "you hua llm tui li yan chi", "这一轮主要", "com.github.android", "LLM optimization"),
    ("mixed_devops", "配置Docker容器", "pei zhi docker rong qi", "开发环境统一", "com.github.android", "Docker mixed"),
    ("mixed_dev", "看看Git提交记录", "kan kan git ti jiao ji lu", "出问题先", "com.github.android", "Git mixed"),
    ("mixed_dev", "打开VSCode调试", "da kai vscode tiao shi", "断点打好后", "com.github.android", "VSCode mixed"),
    ("mixed_mobile", "下载APK安装包", "xia zai apk an zhuang bao", "测试版请直接", "com.tencent.mm", "APK mixed"),
    ("mixed_native", "排查OOM崩溃日志", "pai cha oom beng kui ri zhi", "线上反馈闪退", "com.github.android", "OOM crash"),
    ("mixed_ai", "用Claude做代码审查", "yong claude zuo dai ma shen cha", "合并前习惯", "com.github.android", "Claude mixed"),
    # 10 pure English Zipf-ranking & tech tokens
    ("en_zipf", "the", "the", "", "com.google.android.gm", "Top-1 Zipf English word"),
    ("en_zipf", "hello", "hello", "", "com.tencent.mm", "High-freq greeting vs hell/helvetica"),
    ("en_zipf", "meeting", "meeting", "tomorrow ", "com.google.android.gm", "Workplace English"),
    ("en_zipf", "project", "project", "new ", "com.ss.android.lark", "Workplace English"),
    ("en_zipf", "keyboard", "keyboard", "custom ", "com.github.android", "IME domain English"),
    ("en_zipf", "release", "release", "next ", "com.github.android", "Dev English"),
    ("en_tech", "GitHub", "github", "push to ", "com.github.android", "Canonical casing"),
    ("en_tech", "DeepSeek", "deepseek", "try ", "com.tencent.mm", "AI brand casing"),
    ("en_tech", "Qwen3.5", "qwen3.5", "test ", "com.github.android", "Alphanumeric model"),
    ("en_tech", "Cursor", "cursor", "open ", "com.github.android", "AI IDE casing"),
]

_AXIS4_ENTITIES_HOTWORDS: List[Tuple[str, str, str, str, str, str]] = [
    ("hotword_mixed", "Citywalk", "citywalk", "周末去上海", "com.xingin.xhs", "English hotword"),
    ("poi_local", "护国寺小吃", "hu guo si xiao chi", "去北京一定要尝尝", "com.autonavi.minimap", "Beijing POI"),
    ("entity_game", "黑神话悟空", "hei shen hua wu kong", "昨晚通宵打", "tv.danmaku.bili", "Game entity"),
    ("entity_movie", "哪吒之魔童闹海", "ne zha zhi mo tong nao hai", "春节档票房第一是", "com.sina.weibo", "Movie entity"),
    ("poi_landmark", "三里屯太古里", "san li tun tai gu li", "导航定位到", "com.autonavi.minimap", "Beijing landmark"),
    ("poi_airport", "北京大兴国际机场", "bei jing da xing guo ji ji chang", "航班落地在", "com.autonavi.minimap", "Airport POI"),
    ("poi_scenic", "杭州西湖断桥", "hang zhou xi hu duan qiao", "春天去打卡", "com.autonavi.minimap", "Scenic POI"),
    ("poi_tech", "深圳南山科技园", "shen zhen nan shan ke ji yuan", "公司搬到了", "com.autonavi.minimap", "Tech park POI"),
    ("poi_finance", "上海陆家嘴金融城", "shang hai lu jia zui jin rong cheng", "办公室就在", "com.autonavi.minimap", "Finance district"),
    ("poi_scenic", "成都宽窄巷子", "cheng du kuan zhai xiang zi", "下午去逛逛", "com.autonavi.minimap", "Chengdu POI"),
    ("poi_scenic", "南京夫子庙", "nan jing fu zi miao", "晚上去看灯会去", "com.autonavi.minimap", "Nanjing POI"),
    ("poi_scenic", "西安大唐不夜城", "xi an da tang bu ye cheng", "夜景最美的是", "com.autonavi.minimap", "Xi'an POI"),
    ("poi_scenic", "广州小蛮腰", "guang zhou xiao man yao", "珠江夜游能看到", "com.autonavi.minimap", "Guangzhou POI"),
    ("poi_scenic", "重庆洪崖洞", "chong qing hong ya dong", "拍照机位首选", "com.autonavi.minimap", "Chongqing POI"),
    ("poi_museum", "故宫博物院", "gu gong bo wu yuan", "提前一周预约", "com.autonavi.minimap", "Museum POI"),
    ("poi_museum", "国家博物馆", "guo jia bo wu guan", "周末带孩子去", "com.autonavi.minimap", "Museum POI"),
    ("org_univ", "清华大学", "qing hua da xue", "他本科毕业于", "com.tencent.mm", "University"),
    ("org_univ", "北京大学", "bei jing da xue", "讲座地点在", "com.tencent.mm", "University"),
    ("brand_mixed", "华为Mate", "hua wei mate", "听说新款", "com.sina.weibo", "Mixed brand"),
    ("brand_auto", "小米汽车", "xiao mi qi che", "去门店试驾了", "com.sina.weibo", "Auto brand"),
    ("brand_auto", "比亚迪汉", "bi ya di han", "路上经常看到", "com.autonavi.minimap", "Auto model"),
    ("brand_retail", "泡泡玛特", "pao pao ma te", "又去抽盲盒了", "com.xingin.xhs", "Trendy brand"),
    ("brand_food", "瑞幸咖啡", "rui xing ka fei", "早上顺路买杯", "com.tencent.mm", "Coffee chain"),
    ("brand_food", "蜜雪冰城", "mi xue bing cheng", "楼下新开了家", "com.tencent.mm", "Tea chain"),
    ("brand_food", "霸王茶姬", "ba wang cha ji", "点了一杯伯牙绝弦", "com.xingin.xhs", "Tea chain"),
    ("app_entity", "小红书笔记", "xiao hong shu bi ji", "旅游攻略全看", "com.xingin.xhs", "Social app"),
    ("app_entity", "抖音直播", "dou yin zhi bo", "晚上八点蹲", "com.ss.android.ugc.aweme", "Live stream"),
    ("app_entity", "微信输入法", "wei xin shu ru fa", "对比了一下", "com.tencent.mm", "IME competitor"),
    ("app_entity", "网易云音乐", "wang yi yun yin yue", "歌单都存在", "com.netease.cloudmusic", "Music app"),
    ("app_entity", "高德地图", "gao de di tu", "开车习惯用", "com.autonavi.minimap", "Nav app"),
    ("app_entity", "美团外卖", "mei tuan wai mai", "中午懒得做饭点", "com.sankuai.meituan", "Delivery app"),
    ("brand_logistics", "顺丰快递", "shun feng kuai di", "急件还是发", "com.tencent.mm", "Logistics brand"),
    ("brand_retail", "盒马鲜生", "he ma xian sheng", "下班顺手在", "com.tencent.mm", "Grocery brand"),
    ("brand_retail", "山姆会员店", "shan mu hui yuan dian", "周末开车去逛", "com.xingin.xhs", "Retail club"),
    ("hotword_travel", "特种兵旅游", "te zhong bing lv you", "五一两天跑三城真是", "com.xingin.xhs", "Trending slang"),
]

# Axis 5 specs: (noise_type, gold, pinyin, noisy_pinyin_or_op, prefix_context, notes)
# If noisy_pinyin_or_op starts with "FUZZY:", encode that fuzzy pinyin as noisy_code_14.
# If "SPATIAL:<idx>:<replacement_token>", perturb position idx of code_14 with spatial coords.
# If "SWAP:<idx>", transpose idx and idx+1 in code_14.
# If "ODD_PREFIX", drop last token of code_14 (tests odd-length lookahead stability).
_AXIS5_NOISY_FUZZY: List[Tuple[str, str, str, str, str, str]] = [
    # Fuzzy initials: zh/z, ch/c, sh/s, n/l, f/h (14 cases)
    ("fuzzy_zh_z", "知道", "zhi dao", "FUZZY:zi dao", "我不", "Southern fuzzy zh->z"),
    ("fuzzy_zh_z", "中国", "zhong guo", "FUZZY:zong guo", "来自", "Southern fuzzy zh->z"),
    ("fuzzy_zh_z", "正常", "zheng chang", "FUZZY:zeng chang", "一切都很", "Southern fuzzy zh->z"),
    ("fuzzy_zh_z", "重要", "zhong yao", "FUZZY:zong yao", "这件事非常", "Southern fuzzy zh->z"),
    ("fuzzy_ch_c", "吃饭", "chi fan", "FUZZY:ci fan", "一起去", "Southern fuzzy ch->c"),
    ("fuzzy_ch_c", "出发", "chu fa", "FUZZY:cu fa", "准备什么时候", "Southern fuzzy ch->c"),
    ("fuzzy_ch_c", "处理", "chu li", "FUZZY:cu li", "这个问题我来", "Southern fuzzy ch->c"),
    ("fuzzy_sh_s", "时候", "shi hou", "FUZZY:si hou", "你什么", "Southern fuzzy sh->s"),
    ("fuzzy_sh_s", "手机", "shou ji", "FUZZY:sou ji", "帮我拿一下", "Southern fuzzy sh->s"),
    ("fuzzy_sh_s", "数据", "shu ju", "FUZZY:su ju", "同步一下最新", "Southern fuzzy sh->s"),
    ("fuzzy_n_l", "你好", "ni hao", "FUZZY:li hao", "", "Fuzzy n->l"),
    ("fuzzy_n_l", "那里", "na li", "FUZZY:la li", "我马上到", "Fuzzy n->l"),
    ("fuzzy_n_l", "牛奶", "niu nai", "FUZZY:liu lai", "早上喝一杯热", "Fuzzy n->l"),
    ("fuzzy_f_h", "非常", "fei chang", "FUZZY:hei chang", "谢谢你", "Fuzzy f->h"),
    # Fuzzy finals: an/ang, en/eng, in/ing (9 cases)
    ("fuzzy_an_ang", "方便", "fang bian", "FUZZY:fan bian", "请问现在", "Fuzzy ang->an"),
    ("fuzzy_an_ang", "方案", "fang an", "FUZZY:fan ang", "讨论一下技术", "Fuzzy ang/an swap"),
    ("fuzzy_an_ang", "银行", "yin hang", "FUZZY:yin han", "去楼下", "Fuzzy ang->an"),
    ("fuzzy_en_eng", "真的", "zhen de", "FUZZY:zheng de", "你确定是", "Fuzzy en->eng"),
    ("fuzzy_en_eng", "认真", "ren zhen", "FUZZY:reng zheng", "做事情要", "Fuzzy en->eng"),
    ("fuzzy_en_eng", "成本", "cheng ben", "FUZZY:chen beng", "控制研发", "Fuzzy eng/en swap"),
    ("fuzzy_in_ing", "今天", "jin tian", "FUZZY:jing tian", "", "Fuzzy in->ing"),
    ("fuzzy_in_ing", "辛苦", "xin ku", "FUZZY:xing ku", "大家加班", "Fuzzy in->ing"),
    ("fuzzy_in_ing", "声音", "sheng yin", "FUZZY:shen ying", "调大一点", "Fuzzy eng/in"),
    # Spatial adjacent-key edge taps on 14-key layout (7 cases)
    ("spatial_adjacent", "明天", "ming tian", "SPATIAL:2:E", "我们", "T->E edge slip on tian"),
    ("spatial_adjacent", "酒店", "jiu dian", "SPATIAL:0:G", "预订一家", "J->G edge slip on jiu"),
    ("spatial_adjacent", "公司", "gong si", "SPATIAL:0:D", "明天去", "G->D edge slip on gong"),
    ("spatial_adjacent", "会议", "hui yi", "SPATIAL:1:B", "下午有个", "C->B edge slip on hui"),
    ("spatial_adjacent", "朋友", "peng you", "SPATIAL:0:U", "和几个老", "O->U edge slip on peng"),
    ("spatial_adjacent", "问题", "wen ti", "SPATIAL:0:E", "发现一个新", "Q->E edge slip on wen"),
    ("spatial_adjacent", "时间", "shi jian", "SPATIAL:2:G", "抽一点", "J->G edge slip on jian"),
    # Transposition & odd-prefix intermediate stability (5 cases)
    ("transposition", "我们", "wo men", "SWAP:1", "", "Fast thumb transposition"),
    ("transposition", "可以", "ke yi", "SWAP:1", "这样完全", "Fast thumb transposition"),
    ("odd_prefix_step", "方面", "fang mian", "ODD_PREFIX", "在这两个", "3-token DGm lookahead stability"),
    ("odd_prefix_step", "商旅", "shang lv", "ODD_PREFIX", "北京都季", "3-token UGl lookahead stability"),
    ("odd_prefix_step", "不知", "bu zhi", "ODD_PREFIX", "我也", "3-token BUC lookahead stability"),
]

# Axis 6 specs: (subtag, gold, pinyin, prefix_context, suffix_context, app_package)
_AXIS6_AFTER_CURSOR: List[Tuple[str, str, str, str, str, str]] = [
    ("mid_insert_place", "公司", "gong si", "我明天上午要去", "开一个重要会议", "com.ss.android.lark"),
    ("mid_insert_doc", "合同", "he tong", "请把这份", "签字后发到我邮箱里", "com.alibaba.android.rimet"),
    ("mid_insert_travel", "去上海", "qu shang hai", "帮我订一张明天", "的高铁票", "com.ctrip.android"),
    ("mid_insert_tech", "模型", "mo xing", "这个端侧", "推理速度比之前快多了", "com.github.android"),
    ("mid_insert_food", "海底捞", "hai di lao", "晚上一起去", "吃火锅吧", "com.tencent.mm"),
    ("mid_insert_item", "充电宝", "chong dian bao", "手机快没电了借我", "充一会儿", "com.tencent.mm"),
    ("mid_insert_device", "蓝牙耳机", "lan ya er ji", "刚买的", "怎么连不上手机了", "com.tencent.mm"),
    ("mid_insert_health", "散步", "san bu", "医生建议饭后每天", "半小时", "com.tencent.mm"),
    ("mid_insert_polyphone", "银行", "yin hang", "我去街对面的", "办一张储蓄卡", "com.tencent.mm"),
    ("mid_insert_polyphone", "音乐", "yin yue", "戴上耳机听会儿", "放松一下", "com.netease.cloudmusic"),
    ("mid_insert_polyphone", "重量", "zhong liang", "打包前先称一下包裹的", "再下单", "com.tencent.mm"),
    ("mid_insert_polyphone", "重新", "chong xin", "配置改完需要", "启动一次服务", "com.github.android"),
    ("mid_insert_verb", "参观", "can guan", "买了门票之后可以进去", "两个小时", "com.tencent.mm"),
    ("mid_insert_verb", "餐馆", "can guan", "附近有没有好吃的", "推荐一家", "com.sankuai.meituan"),
    ("mid_insert_quantifier", "航班", "hang ban", "刚才收到通知今晚的", "延误了一小时", "com.ctrip.android"),
    ("mid_insert_noun", "发票", "fa piao", "报销差旅费必须附上", "和行程单", "com.ss.android.lark"),
    ("mid_insert_noun", "密码", "mi ma", "输入三次错误", "账号就会被锁定", "com.tencent.mm"),
    ("mid_insert_noun", "快递", "kuai di", "门卫室里放着你的", "记得下班去取", "com.tencent.mm"),
    ("mid_insert_adj", "明显", "ming xian", "优化之后帧率提升非常", "基本不卡顿了", "com.github.android"),
    ("mid_insert_adj", "严格", "yan ge", "密码框必须执行", "的无痕零记录策略", "com.github.android"),
    ("mid_insert_work", "评审", "ping shen", "方案文档定稿后拉大家做一次", "再开始写代码", "com.ss.android.lark"),
    ("mid_insert_work", "排期", "pai qi", "这个需求太大了得重新评估", "才能上线", "com.ss.android.lark"),
    ("mid_insert_time", "周末", "zhou mo", "平时上班太忙只能等", "再去医院复查", "com.tencent.mm"),
    ("mid_insert_time", "下个月", "xia ge yue", "房租交到月底", "就要续签合同了", "com.tencent.mm"),
    ("mid_insert_weather", "降温", "jiang wen", "天气预报说明天大幅", "出门记得穿外套", "com.tencent.mm"),
    ("mid_insert_food", "冰美式", "bing mei shi", "太困了帮我带一杯", "不加糖谢谢", "com.tencent.mm"),
    ("mid_insert_home", "空调", "kong tiao", "屋里有点闷把", "调低两度吧", "com.tencent.mm"),
    ("mid_insert_study", "论文", "lun wen", "导师让我把这篇", "的实验数据补齐", "com.wps.moffice"),
    ("mid_insert_shop", "退货", "tui huo", "尺码买小了刚在平台上申请了", "等快递上门取件", "com.taobao.taobao"),
    ("mid_insert_car", "充电桩", "chong dian zhuang", "服务区里的快充", "今天居然不用排队", "com.autonavi.minimap"),
    ("mid_insert_dev", "单元测试", "dan yuan ce shi", "提交代码之前务必跑完所有", "确保全部通过", "com.github.android"),
    ("mid_insert_dev", "内存", "nei cun", "输入法主进程常驻", "必须严格控制在八十兆以内", "com.github.android"),
    ("mid_insert_chat", "定位", "ding wei", "快到了把餐厅的", "发到群里吧", "com.tencent.mm"),
    ("mid_insert_travel", "登机口", "deng ji kou", "过了安检直走十分钟就能看到", "别走错了", "com.ctrip.android"),
    ("mid_insert_daily", "钥匙", "yao shi", "出门前检查一下手机和", "都带齐了吗", "com.tencent.mm"),
]

# Axis 7: 7 multi-turn sessions x 5 turns = 35 cases
# (session_id, turn_index, is_repeat_entity, is_undo_turn, subtag, gold, pinyin, prefix_context, notes)
_AXIS7_MULTI_TURN: List[Tuple[str, int, bool, bool, str, str, str, str, str]] = [
    # Session 1: OOV Person Name `林知夏`
    ("s01_person_name", 0, False, False, "oov_name_intro", "林知夏", "lin zhi xia", "新来的产品经理叫", "Turn 0: first introduction"),
    ("s01_person_name", 1, True, False, "oov_name_repeat", "林知夏", "lin zhi xia", "帮我把方案发给", "Turn 1: immediate repeat"),
    ("s01_person_name", 2, True, False, "oov_name_repeat", "林知夏", "lin zhi xia", "下午三点", "Turn 2: novel context repeat"),
    ("s01_person_name", 3, True, False, "oov_name_repeat", "林知夏", "lin zhi xia", "刚才问了一下", "Turn 3: cross-turn recall"),
    ("s01_person_name", 4, True, False, "oov_name_repeat", "林知夏", "lin zhi xia", "会议纪要抄送", "Turn 4: sustained recall"),
    # Session 2: Novel Project Codename `苍穹引擎`
    ("s02_project_codename", 0, False, False, "codename_intro", "苍穹引擎", "cang qiong yin qing", "新内核项目代号定为", "Turn 0: codename intro"),
    ("s02_project_codename", 1, True, False, "codename_repeat", "苍穹引擎", "cang qiong yin qing", "本周重点联调", "Turn 1: repeat"),
    ("s02_project_codename", 2, True, False, "codename_repeat", "苍穹引擎", "cang qiong yin qing", "已经完成", "Turn 2: repeat"),
    ("s02_project_codename", 3, True, False, "codename_repeat", "苍穹引擎", "cang qiong yin qing", "性能压测报告显示", "Turn 3: repeat"),
    ("s02_project_codename", 4, True, False, "codename_repeat", "苍穹引擎", "cang qiong yin qing", "准备全量切换至", "Turn 4: repeat"),
    # Session 3: Mixed Product Name `TypeNeo`
    ("s03_mixed_product", 0, False, False, "mixed_brand_intro", "TypeNeo", "typeneo", "我们正在开发", "Turn 0: mixed brand intro"),
    ("s03_mixed_product", 1, True, False, "mixed_brand_repeat", "TypeNeo", "typeneo", "今天升级了", "Turn 1: repeat"),
    ("s03_mixed_product", 2, True, False, "mixed_brand_repeat", "TypeNeo", "typeneo", "在手机上实测", "Turn 2: repeat"),
    ("s03_mixed_product", 3, True, False, "mixed_brand_repeat", "TypeNeo", "typeneo", "准备发布新版", "Turn 3: repeat"),
    ("s03_mixed_product", 4, True, False, "mixed_brand_repeat", "TypeNeo", "typeneo", "大家都说好用", "Turn 4: repeat"),
    # Session 4: Niche Local POI `老陈记牛肉面`
    ("s04_local_poi", 0, False, False, "niche_poi_intro", "老陈记牛肉面", "lao chen ji niu rou mian", "巷子口新开了家", "Turn 0: POI intro"),
    ("s04_local_poi", 1, True, False, "niche_poi_repeat", "老陈记牛肉面", "lao chen ji niu rou mian", "中午去吃", "Turn 1: repeat"),
    ("s04_local_poi", 2, True, False, "niche_poi_repeat", "老陈记牛肉面", "lao chen ji niu rou mian", "顺路打包两碗", "Turn 2: repeat"),
    ("s04_local_poi", 3, True, False, "niche_poi_repeat", "老陈记牛肉面", "lao chen ji niu rou mian", "推荐你也试试", "Turn 3: repeat"),
    ("s04_local_poi", 4, True, False, "niche_poi_repeat", "老陈记牛肉面", "lao chen ji niu rou mian", "导航直接搜", "Turn 4: repeat"),
    # Session 5: Domain Medical Term `糖化血红蛋白`
    ("s05_medical_domain", 0, False, False, "domain_term_intro", "糖化血红蛋白", "tang hua xue hong dan bai", "体检报告里需要关注", "Turn 0: medical term intro"),
    ("s05_medical_domain", 1, True, False, "domain_term_repeat", "糖化血红蛋白", "tang hua xue hong dan bai", "最近一次测的", "Turn 1: repeat"),
    ("s05_medical_domain", 2, True, False, "domain_term_repeat", "糖化血红蛋白", "tang hua xue hong dan bai", "三个月后复查", "Turn 2: repeat"),
    ("s05_medical_domain", 3, True, False, "domain_term_repeat", "糖化血红蛋白", "tang hua xue hong dan bai", "控制饮食有助于降低", "Turn 3: repeat"),
    ("s05_medical_domain", 4, True, False, "domain_term_repeat", "糖化血红蛋白", "tang hua xue hong dan bai", "医生看了看我的", "Turn 4: repeat"),
    # Session 6: Auto-Phrase Coinage `极速双拼`
    ("s06_auto_phrase", 0, False, False, "auto_phrase_intro", "极速双拼", "ji su shuang pin", "开启全新模式", "Turn 0: segmented coinage"),
    ("s06_auto_phrase", 1, True, False, "auto_phrase_repeat", "极速双拼", "ji su shuang pin", "打字习惯用", "Turn 1: repeat"),
    ("s06_auto_phrase", 2, True, False, "auto_phrase_repeat", "极速双拼", "ji su shuang pin", "盲打首选", "Turn 2: repeat"),
    ("s06_auto_phrase", 3, True, False, "auto_phrase_repeat", "极速双拼", "ji su shuang pin", "朋友问我为什么喜欢", "Turn 3: repeat"),
    ("s06_auto_phrase", 4, True, False, "auto_phrase_repeat", "极速双拼", "ji su shuang pin", "已经离不开", "Turn 4: repeat"),
    # Session 7: Negative Feedback / Swipe-Up Undo Replay
    ("s07_undo_forgetting", 0, False, False, "undo_baseline", "商旅酒店", "shang lv jiu dian", "出差一般住", "Turn 0: target phrase"),
    ("s07_undo_forgetting", 1, False, True, "undo_negative_feedback", "常老酒店", "chang lao jiu dian", "出差一般住", "Turn 1: user mis-selected and swiped-up UNDO"),
    ("s07_undo_forgetting", 2, True, False, "undo_recovery", "商旅酒店", "shang lv jiu dian", "这次去北京还订", "Turn 2: post-undo must prefer 商旅酒店"),
    ("s07_undo_forgetting", 3, True, False, "undo_recovery", "商旅酒店", "shang lv jiu dian", "推荐您去北京都季", "Turn 3: post-undo recall"),
    ("s07_undo_forgetting", 4, True, False, "undo_recovery", "商旅酒店", "shang lv jiu dian", "附近性价比高的", "Turn 4: sustained post-undo recall"),
]


def _build_noisy_code_and_coords(
    codec: XiaoheCodec,
    gold: str,
    code_14: str,
    op: str,
) -> Tuple[str, Optional[List[Dict[str, float]]]]:
    if op.startswith("FUZZY:"):
        fuzzy_py = op[len("FUZZY:") :].strip()
        _, noisy_14 = codec.encode_26_and_14(gold, fuzzy_py, verify_8105=False)
        return noisy_14, None
    if op.startswith("SPATIAL:"):
        _, idx_s, rep_tok = op.split(":")
        idx = int(idx_s)
        orig_tok = code_14[idx]
        assert rep_tok in FLYPY14_ADJACENT.get(orig_tok, ()), (
            f"Spatial slip {orig_tok}->{rep_tok} not adjacent in FLYPY14_ADJACENT"
        )
        noisy_14 = code_14[:idx] + rep_tok + code_14[idx + 1 :]
        # Normalized keycap coordinates: center taps at (0.5, 0.5), perturbed tap near edge (0.94, 0.52)
        coords = [
            {"key_idx": float(i), "x": 0.94 if i == idx else 0.50, "y": 0.52 if i == idx else 0.50}
            for i in range(len(noisy_14))
        ]
        return noisy_14, coords
    if op.startswith("SWAP:"):
        idx = int(op.split(":")[1])
        chars = list(code_14)
        chars[idx], chars[idx + 1] = chars[idx + 1], chars[idx]
        return "".join(chars), None
    if op == "ODD_PREFIX":
        return code_14[:-1], None
    raise ValueError(f"Unsupported noise op: {op}")


def build_seed_cases(codec: Optional[XiaoheCodec] = None) -> List[EvalCase]:
    codec = codec or XiaoheCodec()
    cases: List[EvalCase] = []

    # Axis 1: Daily Chat (35)
    for i, (subtag, gold, py, pre, pkg, notes) in enumerate(_AXIS1_DAILY_CHAT, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax1_{i:03d}",
                axis=AXIS_DAILY_CHAT,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                app_package=pkg,
                notes=notes,
            )
        )

    # Axis 2: Formal / News / Work (35)
    for i, (subtag, gold, py, pre, pkg, notes) in enumerate(_AXIS2_FORMAL_WORK, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax2_{i:03d}",
                axis=AXIS_FORMAL_WORK,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                app_package=pkg,
                notes=notes,
            )
        )

    # Axis 3: Tech / Mixed CN-EN (35)
    for i, (subtag, gold, py, pre, pkg, notes) in enumerate(_AXIS3_TECH_MIXED, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax3_{i:03d}",
                axis=AXIS_TECH_MIXED,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                app_package=pkg,
                notes=notes,
            )
        )

    # Axis 4: Entities / POI / Hotwords (35)
    for i, (subtag, gold, py, pre, pkg, notes) in enumerate(_AXIS4_ENTITIES_HOTWORDS, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax4_{i:03d}",
                axis=AXIS_ENTITIES_HOTWORDS,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                app_package=pkg,
                notes=notes,
            )
        )

    # Axis 5: Noisy / Spatial-Edge / Fuzzy / Typo (35)
    for i, (ntype, gold, py, op, pre, notes) in enumerate(_AXIS5_NOISY_FUZZY, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        noisy_14, coords = _build_noisy_code_and_coords(codec, gold, c14, op)
        cases.append(
            EvalCase(
                case_id=f"ax5_{i:03d}",
                axis=AXIS_NOISY_FUZZY,
                subtag=ntype,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                noisy_code_14=noisy_14,
                noise_type=ntype,
                keystroke_coords=coords,
                prefix_context=pre,
                notes=notes,
            )
        )

    # Axis 6: Mid-Sentence After-Cursor Context (35)
    for i, (subtag, gold, py, pre, suf, pkg) in enumerate(_AXIS6_AFTER_CURSOR, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax6_{i:03d}",
                axis=AXIS_AFTER_CURSOR,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                suffix_context=suf,
                app_package=pkg,
            )
        )

    # Axis 7: Multi-Turn Online Learning Replay (35)
    for i, (sid, tidx, is_rep, is_undo, subtag, gold, py, pre, notes) in enumerate(_AXIS7_MULTI_TURN, start=1):
        c26, c14 = codec.encode_26_and_14(gold, py, verify_8105=True)
        cases.append(
            EvalCase(
                case_id=f"ax7_{i:03d}",
                axis=AXIS_MULTI_TURN_REPLAY,
                subtag=subtag,
                gold=gold,
                pinyin=py,
                code_26=c26,
                code_14=c14,
                prefix_context=pre,
                session_id=sid,
                turn_index=tidx,
                is_repeat_entity=is_rep,
                is_undo_turn=is_undo,
                notes=notes,
            )
        )

    return cases


def merge_public_pool(
    pool_path: Path,
    codec: XiaoheCodec,
    max_per_group: int = 400,
) -> List[EvalCase]:
    """Optional scaling helper: ingest sentences-ctx-v1 `pool.jsonl` into Axis 1 & Axis 2."""
    by_axis: Dict[str, List[EvalCase]] = {AXIS_DAILY_CHAT: [], AXIS_FORMAL_WORK: []}
    for line in pool_path.read_text(encoding="utf-8").splitlines():
        r = json.loads(line)
        if r.get("style") != "full" or len(r.get("gold", "")) < 2:
            continue
        gold = r["gold"]
        py_flat = r["input"]
        # Resolve exact syllable boundaries via 8105 readings (mirrors bench_flypy14.py)
        starts: Dict[int, List[str]] = {0: []}
        for ch in gold:
            nxt: Dict[int, List[str]] = {}
            for j, head in starts.items():
                for s in sorted(codec.char_readings.get(ch, ())):
                    if s in codec.py_to_xh and py_flat.startswith(s, j):
                        nxt[j + len(s)] = head + [s]
            starts = nxt
        syls = starts.get(len(py_flat))
        if not syls:
            continue
        py_spaced = " ".join(syls)
        c26, c14 = codec.encode_26_and_14(gold, py_spaced, verify_8105=True)
        axis = AXIS_FORMAL_WORK if r.get("source") == "gov" else AXIS_DAILY_CHAT
        ctx_lines = str(r.get("context", "")).strip().splitlines()
        ctx = (ctx_lines[-1] if ctx_lines else "").replace("\t", " ")[-32:]
        by_axis[axis].append(
            EvalCase(
                case_id=f"pub_{r['id']}",
                axis=axis,
                subtag=f"public_{r.get('level', 'sent')}",
                gold=gold,
                pinyin=py_spaced,
                code_26=c26,
                code_14=c14,
                prefix_context=ctx,
            )
        )
    out: List[EvalCase] = []
    for axis, rows in by_axis.items():
        rows.sort(key=lambda c: hashlib.sha256(c.case_id.encode()).digest())
        out.extend(rows[:max_per_group])
    return out


def validate_corpus(path: Path, codec: Optional[XiaoheCodec] = None) -> Dict[str, object]:
    codec = codec or XiaoheCodec()
    cases = load_cases_jsonl(path)
    seen_ids = set()
    errors: List[str] = []
    axis_counts: Counter = Counter()

    for c in cases:
        if c.case_id in seen_ids:
            errors.append(f"Duplicate case_id: {c.case_id}")
        seen_ids.add(c.case_id)
        axis_counts[c.axis] += 1
        errors.extend(codec.verify_case(c))

    missing_axes = [ax for ax in ALL_AXES if axis_counts[ax] == 0]
    if missing_axes:
        errors.append(f"Missing axes: {missing_axes}")

    if errors:
        raise ValueError(f"Corpus validation failed ({len(errors)} errors):\n  " + "\n  ".join(errors[:20]))

    return {
        "path": str(path),
        "total_cases": len(cases),
        "axis_counts": {ax: axis_counts[ax] for ax in ALL_AXES},
        "errors": 0,
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Build & validate TypeNeo Eval Suite v2 corpus")
    p.add_argument("--build", action="store_true", help="Generate seed_cases.jsonl verified against Flypy14KeyHelper.kt")
    p.add_argument("--output", "-o", type=Path, default=DEFAULT_OUTPUT, help="Output JSONL path")
    p.add_argument("--merge-public-pool", type=Path, default=None, help="Optional sentences-ctx-v1 pool.jsonl to append")
    p.add_argument("--max-public-per-axis", type=int, default=400)
    p.add_argument("--validate", type=Path, default=None, help="Validate an existing corpus JSONL")
    args = p.parse_args(argv)

    codec = XiaoheCodec()
    did = False

    if args.build:
        cases = build_seed_cases(codec)
        if args.merge_public_pool:
            cases.extend(merge_public_pool(args.merge_public_pool, codec, max_per_group=args.max_public_per_axis))
        save_cases_jsonl(cases, args.output)
        summary = validate_corpus(args.output, codec)
        print("=== Built & Validated Eval Corpus ===")
        print(json.dumps(summary, indent=2, ensure_ascii=False))
        did = True

    if args.validate:
        summary = validate_corpus(args.validate, codec)
        print("=== Eval Corpus Validation PASSED ===")
        print(json.dumps(summary, indent=2, ensure_ascii=False))
        did = True

    if not did:
        p.print_help()
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
