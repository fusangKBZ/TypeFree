package com.typefree.ime.ime.engine

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Shared compact English lexicon loader for multi-letter keyboards (14-key Xiaohe & T9 9-key).
 *
 * Parses the bundled Rime `en_dicts/en_ext.dict.yaml` and `en_dicts/en.dict.yaml` (~25k words)
 * once in a background thread and assigns frequency-tiered weights using a curated high-frequency
 * English rank list so common everyday words (`good`, `home`, `hello`, `meeting`, `project`, ...)
 * always outrank rare collisions under ambiguous 14-key / T9 key mappings.
 */
object CompactEnglishLexicon {

    const val EN_DICT_ASSET_PATH = "rime/en_dicts/en.dict.yaml"
    const val EN_EXT_DICT_ASSET_PATH = "rime/en_dicts/en_ext.dict.yaml"
    const val EN_DICT_RELATIVE_PATH = "en_dicts/en.dict.yaml"
    const val EN_EXT_DICT_RELATIVE_PATH = "en_dicts/en_ext.dict.yaml"

    data class EnglishWordEntry(
        val text: String,
        val lowerCode: String,
        val weight: Int
    )

    /**
     * Curated lowercase codes allowed to surface during Chinese-first mixed input
     * (everyday high-frequency abbreviations like `OK`, `App`, `WiFi`, `PDF`, `VIP` +
     * mainstream AI/LLM products, companies, and developer terms like `AI`, `ChatGPT`,
     * `Claude`, `Gemini`, `DeepSeek`, `OpenAI`, `Anthropic`, `Cursor`, `MCP`, `LLM`, `Agent`).
     *
     * General 25k English vocabulary (`en.dict.yaml`) is reserved for pure-English /
     * no-Chinese-candidate fallback or explicit exact-letter swipe input so Chinese typing
     * is never crowded out by incidental English collisions.
     */
    val CURATED_MIXED_ENGLISH_CODES: Set<String> by lazy {
        CURATED_MIXED_ENGLISH_BLOB
            .split(',', ' ', '\t', '\r', '\n')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toHashSet()
    }

    fun isCuratedMixedEnglish(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val lower = clean.lowercase(Locale.ROOT)
        if (lower in CURATED_MIXED_ENGLISH_CODES) return true
        val alphaOnly = buildString(lower.length) {
            for (ch in lower) {
                if (ch in 'a'..'z' || ch in '0'..'9') append(ch)
            }
        }
        return alphaOnly.isNotEmpty() && alphaOnly in CURATED_MIXED_ENGLISH_CODES
    }

    fun isPureAsciiEnglishCandidate(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        var hasLetter = false
        for (ch in clean) {
            if (ch.code > 0x7E) return false
            if (ch in 'a'..'z' || ch in 'A'..'Z') hasLetter = true
        }
        return hasLetter
    }

    private const val CURATED_MIXED_ENGLISH_BLOB = """
ai,ok,okay,app,api,apk,pdf,ppt,vip,wifi,ios,mac,ipad,iphone,android,windows,linux,macos,
wechat,alipay,qq,ktv,atm,cbd,ceo,cto,kpi,okr,diy,bgm,vs,ps,pr,hr,ip,it,ui,ux,vr,ar,pc,os,pm,qa,id,
usb,nfc,gps,vpn,url,http,https,json,yaml,html,css,sql,ssh,adb,ndk,jni,anr,oom,
cpu,gpu,tpu,npu,cuda,ram,ssd,cli,ide,sdk,git,bug,demo,rime,
chatgpt,gpt,openai,claude,anthropic,gemini,deepseek,grok,xai,qwen,kimi,doubao,glm,minimax,
llama,meta,mistral,cursor,copilot,windsurf,antigravity,codex,devin,perplexity,midjourney,
sora,runway,manus,openclaw,huggingface,nvidia,google,apple,microsoft,github,gitlab,
ollama,vllm,lmstudio,comfyui,dify,coze,n8n,langchain,mcp,llm,vlm,moe,rag,agent,token,prompt,lora,
typeneo,typefree,python,kotlin,java,swift,rust,docker,gradle,cmake,vscode,notion,figma,excel,word,
chrome,safari,bilibili,youtube,spotify,netflix,discord,telegram,whatsapp,slack,steam,switch,
xiaomi,hyperos,typescript,javascript
"""

    private val COMMON_RANK_WEIGHTS: Map<String, Int> by lazy {
        val map = HashMap<String, Int>(2048)
        var rank = 0
        for (raw in HIGH_FREQ_ENGLISH_BLOB.split(',', ' ', '\t', '\r', '\n')) {
            val word = raw.trim().lowercase(Locale.ROOT)
            if (word.length in 2..20 && isPureAsciiLower(word) && !map.containsKey(word)) {
                // Tier 3 frequency gradient: 810 down to 720 (stays below Tier 1 curated 900+ & Tier 2 cn_en 820+)
                val weight = (810 - (rank / 14)).coerceAtLeast(720)
                map[word] = weight
                rank++
            }
        }
        map
    }

    /**
     * Loads the shared English lexicon from APK assets (`en_ext.dict.yaml` + `en.dict.yaml`).
     */
    fun loadFromContextAssets(context: Context): List<EnglishWordEntry> {
        val enExtStream = runCatching { context.assets.open(EN_EXT_DICT_ASSET_PATH) }.getOrNull()
        val enStream = runCatching { context.assets.open(EN_DICT_ASSET_PATH) }.getOrNull()
        return try {
            loadFromStreams(enStream = enStream, enExtStream = enExtStream)
        } finally {
            runCatching { enExtStream?.close() }
            runCatching { enStream?.close() }
        }
    }

    /**
     * Loads the shared English lexicon from a Rime shared directory on disk (if present).
     */
    fun loadFromRimeSharedDir(sharedDir: File): List<EnglishWordEntry> {
        val extFile = File(sharedDir, EN_EXT_DICT_RELATIVE_PATH).takeIf { it.isFile && it.length() > 0L }
        val enFile = File(sharedDir, EN_DICT_RELATIVE_PATH).takeIf { it.isFile && it.length() > 0L }
        val enExtStream = extFile?.let { runCatching { FileInputStream(it) }.getOrNull() }
        val enStream = enFile?.let { runCatching { FileInputStream(it) }.getOrNull() }
        return try {
            loadFromStreams(enStream = enStream, enExtStream = enExtStream)
        } finally {
            runCatching { enExtStream?.close() }
            runCatching { enStream?.close() }
        }
    }

    /**
     * Parses Rime English dict streams and merges them with the built-in high-frequency core list.
     */
    fun loadFromStreams(
        enStream: InputStream?,
        enExtStream: InputStream?
    ): List<EnglishWordEntry> {
        val byLowerCode = LinkedHashMap<String, EnglishWordEntry>(24_576)

        // Seed high-frequency core words so even without external streams, everyday English works offline.
        for ((lower, weight) in COMMON_RANK_WEIGHTS) {
            byLowerCode[lower] = EnglishWordEntry(text = lower, lowerCode = lower, weight = weight)
        }

        // Parse `en_ext.dict.yaml` first (tech/internet/abbreviations with curated casing)
        if (enExtStream != null) {
            parseRimeDictStream(
                inputStream = enExtStream,
                baseWeight = 640,
                preferOverExistingSameWeight = true,
                target = byLowerCode
            )
        }

        // Parse `en.dict.yaml` (~23k general English words)
        if (enStream != null) {
            parseRimeDictStream(
                inputStream = enStream,
                baseWeight = 580,
                preferOverExistingSameWeight = false,
                target = byLowerCode
            )
        }

        return ArrayList(byLowerCode.values)
    }

    /**
     * Returns only the built-in high-frequency English core list (~1.3k words) for immediate
     * cold-start availability before background asset loading finishes.
     */
    fun builtInHighFreqEntries(): List<EnglishWordEntry> {
        return COMMON_RANK_WEIGHTS.entries.map { (lower, weight) ->
            EnglishWordEntry(text = lower, lowerCode = lower, weight = weight)
        }
    }

    private fun parseRimeDictStream(
        inputStream: InputStream,
        baseWeight: Int,
        preferOverExistingSameWeight: Boolean,
        target: MutableMap<String, EnglishWordEntry>
    ) {
        var inHeader = false
        BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    line = reader.readLine()
                    continue
                }
                if (trimmed == "---") {
                    inHeader = true
                    line = reader.readLine()
                    continue
                }
                if (trimmed == "...") {
                    inHeader = false
                    line = reader.readLine()
                    continue
                }
                if (inHeader) {
                    line = reader.readLine()
                    continue
                }

                val tabIdx = trimmed.indexOf('\t')
                val rawWord: String
                val rawCode: String
                if (tabIdx > 0 && tabIdx < trimmed.lastIndex) {
                    rawWord = trimmed.substring(0, tabIdx).trim()
                    rawCode = trimmed.substring(tabIdx + 1).substringBefore('\t').trim()
                } else {
                    rawWord = trimmed
                    rawCode = trimmed
                }

                val lowerCode = rawCode.lowercase(Locale.ROOT)
                if (
                    rawWord.length in 2..20 &&
                    lowerCode.length in 2..20 &&
                    isPureAsciiLower(lowerCode) &&
                    isCleanEnglishDisplayText(rawWord)
                ) {
                    val commonWeight = COMMON_RANK_WEIGHTS[lowerCode]
                    val casingBonus = when {
                        rawWord == lowerCode -> 12
                        rawWord.any { it in 'A'..'Z' } && rawWord.any { it in 'a'..'z' } -> 6
                        else -> 0
                    }
                    val lenBonus = when (lowerCode.length) {
                        in 4..7 -> 6
                        in 8..10 -> 2
                        else -> 0
                    }
                    val computedWeight = commonWeight ?: (baseWeight + casingBonus + lenBonus)
                    val existing = target[lowerCode]
                    if (existing == null) {
                        target[lowerCode] = EnglishWordEntry(
                            text = rawWord,
                            lowerCode = lowerCode,
                            weight = computedWeight
                        )
                    } else if (
                        computedWeight > existing.weight ||
                        (preferOverExistingSameWeight && computedWeight == existing.weight && rawWord != existing.text)
                    ) {
                        // Keep canonical casing from en_ext when weight ties, or adopt higher-weight entry.
                        val keepText = if (commonWeight != null && rawWord.equals(lowerCode, ignoreCase = true) && !preferOverExistingSameWeight) {
                            // For common words seeded in lowercase, prefer lowercase unless capitalized proper noun in en.dict
                            if (existing.text == lowerCode && rawWord == lowerCode) lowerCode else existing.text
                        } else {
                            rawWord
                        }
                        target[lowerCode] = EnglishWordEntry(
                            text = keepText,
                            lowerCode = lowerCode,
                            weight = maxOf(existing.weight, computedWeight)
                        )
                    }
                }
                line = reader.readLine()
            }
        }
    }

    private fun isPureAsciiLower(s: String): Boolean {
        for (ch in s) {
            if (ch !in 'a'..'z') return false
        }
        return true
    }

    private fun isCleanEnglishDisplayText(s: String): Boolean {
        for (ch in s) {
            if (ch.code < 0x21 || ch.code > 0x7E) return false
        }
        // Skip noisy symbols/punctuation-heavy tokens while allowing apostrophes/dots/hyphens in abbreviations
        return s.any { it in 'a'..'z' || it in 'A'..'Z' }
    }

    /**
     * Ordered high-frequency English core vocabulary (~1,200 everyday + workplace + tech words)
     * used to rank ambiguous 14-key and T9 English collisions accurately.
     */
    private const val HIGH_FREQ_ENGLISH_BLOB = """
the,and,for,you,are,not,can,have,this,that,with,from,they,will,your,what,when,more,about,just,like,time,good,home,work,make,know,take,come,see,look,want,give,use,find,tell,ask,seem,feel,try,leave,call,need,help,talk,turn,start,show,hear,play,run,move,live,hold,bring,write,read,send,open,close,stop,wait,keep,meet,pay,put,get,got,say,said,did,was,were,been,has,had,does,done,yes,no,ok,okay,hi,hey,hello,thanks,thank,sorry,please,sure,fine,nice,cool,great,best,better,well,very,much,many,most,some,any,all,one,two,three,four,five,six,seven,eight,nine,ten,first,second,third,next,last,new,old,big,small,long,short,high,low,fast,slow,easy,hard,free,busy,full,empty,true,false,right,left,back,here,there,where,who,why,how,now,then,today,tomorrow,yesterday,morning,afternoon,evening,night,tonight,week,weekend,month,year,day,hour,minute,second,soon,later,early,late,always,never,often,sometimes,usually,already,still,again,also,too,only,really,actually,maybe,perhaps,probably,please,welcome,happy,love,hope,wish,miss,care,mind,idea,plan,goal,task,job,team,group,boss,staff,user,name,phone,email,mail,text,chat,voice,call,video,photo,image,music,movie,game,book,news,blog,post,link,page,site,web,wifi,app,code,data,file,doc,note,list,line,word,key,card,bank,cash,card,money,price,cost,pay,order,shop,store,buy,sell,sale,deal,gift,food,eat,drink,water,tea,coffee,milk,cake,lunch,dinner,breakfast,hotel,room,house,door,desk,chair,bed,car,bus,train,plane,trip,travel,road,way,map,city,town,park,school,class,study,learn,test,exam,grade,score,paper,report,review,check,issue,bug,fix,patch,build,run,push,pull,merge,branch,commit,clone,debug,deploy,release,update,upgrade,install,setup,config,setting,option,menu,view,mode,theme,style,color,size,font,icon,logo,chart,graph,table,form,input,output,click,tap,press,swipe,scroll,zoom,copy,paste,cut,undo,redo,save,load,share,print,export,import,sync,backup,reset,clear,clean,delete,remove,add,edit,create,change,switch,select,search,filter,sort,match,count,total,sum,avg,min,max,top,end,begin,finish,ready,done,pass,fail,error,warn,info,log,trace,cache,store,cloud,local,host,port,proxy,route,path,url,http,https,api,sdk,cli,gui,ide,cpu,gpu,ram,rom,ssd,usb,nfc,gps,vpn,dns,ssh,tcp,udp,sql,json,yaml,xml,html,css,java,kotlin,python,swift,rust,node,react,vue,linux,macos,windows,android,ios,ipad,iphone,mac,apple,google,chrome,safari,github,gitlab,docker,gradle,cmake,cursor,claude,gemini,openai,chatgpt,deepseek,wechat,alipay,taobao,douyin,bilibili,youtube,twitter,spotify,netflix,discord,slack,notion,figma,excel,powerpoint,outlook,gmail,icloud,steam,switch,xbox,sony,xiaomi,huawei,samsung,intel,nvidia,amd,
able,above,accept,access,account,across,act,action,active,actual,adapt,address,admin,admit,adopt,adult,advance,advice,advise,affair,affect,afford,afraid,after,age,agency,agent,ago,agree,ahead,aid,aim,air,airport,alarm,album,alert,align,alive,allow,almost,alone,along,alter,among,amount,analysis,analyze,angle,angry,animal,annual,another,answer,anyone,anything,anyway,apart,appeal,appear,apply,appoint,approach,approve,area,argue,arise,arm,army,around,arrange,arrive,art,article,artist,aside,asleep,aspect,assess,asset,assign,assist,assume,assure,attach,attack,attempt,attend,attention,attitude,attract,audience,audit,august,aunt,author,auto,autumn,available,average,avoid,awake,award,aware,away,awesome,awful,
baby,bad,bag,balance,ball,ban,band,bar,bare,base,basic,basis,basket,batch,bath,battery,battle,beach,bean,bear,beat,beauty,became,because,become,beef,beer,before,began,behind,being,belief,believe,bell,belong,below,belt,bench,bend,benefit,beside,bet,between,beyond,bicycle,bill,billion,binary,bind,biology,bird,birth,birthday,bit,bite,black,blade,blame,blank,blind,block,blood,blow,blue,board,boat,body,boil,bold,bomb,bond,bone,bonus,boost,boot,border,bore,boring,born,borrow,both,bother,bottle,bottom,bought,bounce,bound,bowl,box,boy,brain,brand,brave,bread,break,breath,bridge,brief,bright,broad,broke,broken,brother,brought,brown,browse,browser,brush,budget,buffer,bullet,bunch,bundle,burden,burn,burst,butter,button,buyer,bye,
cabin,cable,cafe,calendar,calm,came,camera,camp,campus,cancel,cancer,candidate,candle,cannot,canvas,cap,capable,capacity,capital,captain,capture,carbon,career,careful,carpet,carrier,carry,cart,case,castle,casual,cat,catch,category,caught,cause,cave,ceiling,celebrate,cell,cent,center,central,century,certain,chain,challenge,chamber,champion,chance,channel,chapter,character,charge,charity,charm,chase,cheap,cheat,cheek,cheer,cheese,chef,chemical,chest,chicken,chief,child,children,chin,chip,choice,choose,chosen,church,circle,circuit,citizen,civil,claim,classic,classroom,clause,clay,clerk,climate,climb,clinic,clock,closer,cloth,clothes,cluster,coach,coal,coast,coat,coding,coin,cold,collapse,collect,college,column,combine,comedy,comfort,command,comment,commerce,common,communicate,community,company,compare,compete,compile,complain,complete,complex,component,compose,compute,computer,concept,concern,concert,conclude,concrete,condition,conduct,conference,confirm,conflict,connect,consent,consider,consist,console,constant,construct,consume,contact,contain,content,contest,context,continue,contract,contrast,control,convert,cook,cookie,cooking,copper,core,corn,corner,correct,cotton,council,counter,country,county,couple,courage,course,court,cousin,cover,cow,crack,craft,crash,crazy,cream,creator,credit,crew,crime,crisis,critic,crop,cross,crowd,crown,crucial,cruel,crush,cry,crystal,culture,cup,cure,curious,current,custom,customer,cycle,
dad,daily,damage,dance,danger,dark,date,daughter,dawn,dead,deaf,dealer,dear,death,debate,debt,decade,december,decide,decision,deck,declare,decline,decode,decorate,decrease,deep,deer,defeat,defend,define,degree,delay,deliver,delivery,demand,demo,deny,department,depend,deposit,depth,derive,describe,desert,deserve,design,desire,desktop,despite,detail,detect,determine,develop,developer,device,devote,dialog,diamond,diary,dict,die,diet,differ,difference,different,difficult,dig,digital,dim,direct,direction,director,dirt,dirty,disable,disagree,discard,discover,discuss,disease,dish,disk,dismiss,display,distance,distinct,distribute,district,divide,doctor,document,dog,doll,dollar,domain,domestic,donate,double,doubt,down,download,dozen,draft,drag,dragon,drama,draw,drawn,dream,dress,drew,drift,drill,drive,driver,drop,drug,drum,dry,dual,duck,due,dull,dump,during,dust,duty,dynamic,
each,eager,ear,earn,earth,ease,east,eastern,economic,economy,edge,editor,educate,education,effect,effective,effort,egg,either,elder,elect,election,electric,element,elephant,eleven,else,emerge,emergency,emotion,emperor,employ,employee,employer,enable,encode,encounter,encourage,ending,enemy,energy,enforce,engage,engine,engineer,enhance,enjoy,enormous,enough,ensure,enter,entire,entity,entry,envelope,environment,equal,equip,equipment,equity,era,escape,especially,essay,essential,establish,estate,estimate,etc,ethics,ethnic,europe,evaluate,even,event,eventually,ever,every,everyone,everything,everywhere,evidence,evil,exact,exactly,example,exceed,excellent,except,exchange,excite,excited,exciting,exclude,excuse,execute,exercise,exhibit,exist,exit,expand,expect,expense,expensive,experience,experiment,expert,explain,explicit,explore,expose,express,extend,extent,external,extra,extract,extreme,eye,
fabric,face,facility,fact,factor,factory,faculty,fade,failure,fair,fairly,faith,fall,fallen,familiar,family,famous,fan,fancy,far,fare,farm,farmer,fashion,fat,fate,father,fault,favor,favorite,fear,feature,february,federal,fee,feed,feedback,feeling,feet,fell,fellow,felt,female,fence,festival,few,fewer,fiber,fiction,field,fifteen,fifth,fifty,fight,figure,fill,film,final,finally,finance,finding,finger,fire,firm,fish,fist,fit,fitness,fixed,flag,flame,flash,flat,flavor,flew,flex,flight,flip,float,flood,floor,flour,flow,flower,flu,fly,flying,focus,fog,fold,folder,folk,follow,fond,fool,foot,football,force,forecast,foreign,forest,forever,forget,forgive,forgot,fork,formal,format,former,formula,forth,fortune,forty,forum,forward,found,founder,fourth,fox,frame,framework,frank,fraud,freedom,freeze,french,frequent,fresh,friday,fridge,friend,friendly,friendship,frighten,frog,front,frost,frozen,fruit,fuel,fulfill,fun,function,fund,funding,funeral,funny,fur,furniture,further,future,
gadget,gain,galaxy,gallery,gaming,gang,gap,garage,garden,garlic,gas,gate,gather,gave,gear,gender,general,generally,generate,generation,generic,generous,genius,gentle,genuine,gesture,ghost,giant,girl,glad,glance,glass,global,globe,glory,glove,glow,glue,goat,god,goes,gold,golden,golf,gone,govern,government,grab,grace,grad,grain,gram,grand,grandfather,grandmother,grant,grape,graphic,grasp,grass,grateful,grave,gravity,gray,green,greet,grew,grey,grid,grip,grocery,ground,grow,growth,guard,guess,guest,guide,guilty,guitar,gun,guy,gym,
habit,hack,hair,half,hall,ham,hand,handle,handler,hang,happen,harbor,hardly,hardware,harm,harmony,harvest,hat,hate,hawk,hazard,head,header,heal,health,healthy,heap,heart,heat,heater,heaven,heavy,heel,height,held,hell,helper,helpful,hence,her,herb,here,heritage,hero,hers,herself,hesitate,hidden,hide,higher,highly,highway,hike,hill,him,himself,hint,hip,hire,his,history,hit,hobby,hole,holiday,hollow,holy,honest,honey,honor,hook,horizon,horn,horror,horse,hospital,hostile,hot,hourly,however,hub,hug,huge,human,humble,humor,hundred,hung,hunger,hungry,hunt,hunter,hurry,hurt,husband,hybrid,
ice,icy,ideal,identify,identity,idle,ignore,ill,illegal,illness,imagine,immediate,impact,implement,imply,impose,impossible,impress,improve,impulse,in,inch,incident,include,income,increase,indeed,independent,index,indicate,individual,indoor,industry,infant,inform,information,initial,inject,injury,ink,inline,inner,innocent,inquiry,insect,insert,inside,insight,insist,inspect,inspire,instance,instant,instead,instinct,institute,instrument,insurance,integer,intend,intense,intent,interact,interest,interested,interesting,interface,interim,internal,international,internet,interpret,interval,interview,intimate,into,introduce,invade,invent,invest,invite,invoke,involve,iron,island,it,item,its,itself,
jacket,jail,jam,january,japan,jar,jaw,jazz,jealous,jean,jeep,jet,jewelry,join,joint,joke,journal,journey,joy,judge,juice,july,jump,june,jungle,junior,junk,jury,justice,justify,
keen,keeper,kept,kernel,kettle,keyboard,keynote,keyword,kick,kid,kids,kill,killer,kind,kindly,king,kingdom,kiss,kit,kitchen,kite,knee,knew,knife,knight,knit,knock,knot,knowledge,known,korean,
lab,label,labor,lack,ladder,lady,laid,lake,lamb,lamp,land,landing,lane,lang,language,lap,laptop,large,largely,larger,largest,laser,lasting,latter,laugh,launch,laundry,law,lawn,lawyer,lay,layer,layout,lazy,lead,leader,leading,leaf,league,leak,lean,leap,lease,least,leather,lecture,led,leg,legacy,legal,legend,leisure,lemon,lend,length,lens,less,lesson,let,letter,level,liberal,liberty,library,license,lid,lie,life,lifetime,lift,light,likely,limb,lime,limit,linear,linker,lion,lip,liquid,listen,literal,little,lively,living,loaded,loader,loan,locate,lock,locked,locker,logic,london,lonely,longer,lookup,loop,loose,lord,lose,loss,lost,lot,lots,loud,lounge,lovely,lover,lower,loyal,luck,lucky,lump,lung,luxury,
machine,mad,madam,made,magic,magnet,maid,main,mainly,maintain,major,maker,making,male,mall,mama,man,manage,manager,manner,manual,margin,marine,mark,marker,market,marriage,married,marry,mars,mask,mass,master,mat,material,math,matrix,matter,mature,maximum,may,maybe,mayor,meal,mean,meaning,means,meanwhile,measure,meat,mechanic,media,medical,medicine,medium,melt,member,memo,memory,men,mental,mention,mentor,merely,merger,merit,mess,message,met,metal,meter,method,metric,mice,mid,middle,might,migrate,mild,mile,military,mill,million,mineral,mini,minimal,minimum,mining,minister,minor,mint,miracle,mirror,misery,missed,missing,mission,mistake,mix,mobile,mock,model,modern,modest,modify,module,mold,mom,moment,monday,monitor,monkey,mood,moon,moral,moreover,mortal,mostly,mother,motion,motive,motor,mount,mountain,mouse,mouth,moving,mud,mug,murder,muscle,museum,mutual,my,myself,mystery,myth,
nail,naked,namely,nap,narrow,nation,national,native,natural,nature,navy,near,nearby,nearly,neat,necessary,neck,needed,needle,negative,neighbor,neither,nephew,nerve,nervous,nest,nested,net,network,neutral,newest,newly,newton,nicely,nick,niece,noble,nobody,nod,node,noise,nominal,none,noon,nor,norm,normal,north,northern,nose,notable,notice,notify,noun,novel,nowhere,nuclear,null,number,numerous,nurse,nut,
oak,oath,obey,object,oblige,observe,obtain,obvious,occasion,occupy,occur,ocean,october,odd,odds,of,off,offend,offer,officer,official,offset,oil,older,olive,olympic,omega,on,once,onion,online,onto,opaque,opener,openly,operate,operation,opinion,opponent,opportunity,oppose,opposite,optic,optimal,or,oral,orange,orbit,ordinary,organ,organic,organization,organize,orient,origin,original,other,otherwise,ought,ounce,our,ours,ourselves,out,outcome,outdoor,outer,outfit,outlet,outline,outside,oval,oven,over,overall,overcome,overlap,overlook,oversea,owe,owl,own,owner,oxygen,
pace,pack,package,packet,pad,paddle,paid,pain,paint,painter,pair,pal,palace,pale,palm,pan,pane,panel,panic,pants,papa,parade,parcel,pardon,parent,parish,parking,part,partial,participate,particular,particularly,partner,party,passage,passenger,passing,passion,passive,password,past,pat,patent,patient,patrol,pattern,pause,pave,payment,pea,peace,peach,peak,peanut,pear,peasant,peer,pen,pencil,pending,penny,people,pepper,per,perceive,percent,percentage,perfect,perform,performance,period,permanent,permission,permit,persist,person,personal,persuade,pet,petrol,phase,phenomenon,philosophy,physics,piano,pick,pickup,picnic,picture,pie,piece,pig,pile,pill,pilot,pin,pine,pink,pioneer,pipe,pit,pitch,pity,pixel,pizza,place,plain,planet,planned,planner,plant,plasma,plastic,plate,platform,player,plea,pleasant,pleasure,pledge,plenty,plot,plug,plugin,plus,pocket,pod,poem,poet,poetry,point,poison,poke,pole,police,policy,polish,polite,political,politics,poll,pollute,polo,pond,ponder,pool,poor,pop,pope,popular,population,pork,portal,portion,portrait,pose,position,positive,possess,possible,possibly,postal,poster,pot,potato,potent,potential,pound,pour,powder,power,powerful,practical,practice,praise,pray,prayer,preach,predict,prefer,prefix,premier,prepare,presence,present,preserve,president,pressure,pretty,prevent,preview,previous,pride,priest,primary,prime,prince,princess,principal,principle,printer,prior,priority,prison,privacy,private,prize,probable,probably,problem,procedure,proceed,process,produce,product,production,prof,profession,professional,professor,profile,profit,program,progress,project,promise,promote,prompt,proof,proper,properly,property,propose,protect,protein,protest,proud,prove,provide,province,pub,public,publish,pulling,pump,punch,punish,pupil,purchase,pure,purely,purple,purpose,purse,pursue,pushing,puzzle,
qualify,quality,quantity,quarter,queen,query,quest,question,queue,quick,quickly,quiet,quietly,quit,quite,quiz,quote,
rabbit,race,racial,rack,radar,radial,radio,radius,rage,raid,rail,rain,raise,rally,random,range,rank,rapid,rare,rarely,rat,rate,rather,rating,ratio,rational,raw,ray,reach,react,reaction,reader,reality,realize,rear,reason,reasonable,rebel,rebuild,recall,receipt,receive,recent,recently,recipe,reckon,recognize,recommend,record,recover,recruit,red,reduce,refer,reference,reflect,reform,refuse,regard,regime,region,register,regret,regular,reject,relate,relation,relationship,relative,relax,relevant,relief,relieve,religion,rely,remain,remark,remedy,remember,remind,remote,render,rent,rental,repair,repeat,replace,reply,represent,republic,request,require,rescue,research,reserve,reside,resident,resign,resist,resolve,resort,resource,respect,respond,response,responsibility,responsible,rest,restaurant,restore,result,resume,retail,retain,retire,return,reveal,revenue,reverse,revise,revive,reward,rhythm,ribbon,rice,rich,richer,rid,ride,rider,ridge,rifle,rigid,ring,riot,rip,ripe,rise,risk,river,roar,rob,robot,robust,rock,rocket,rod,role,roll,roller,roman,romantic,roof,rook,root,rope,rose,roster,rotate,rough,roughly,round,routine,row,royal,rub,rubber,ruby,rude,rug,ruin,rule,ruling,runner,rural,rush,
sack,sacred,sad,saddle,safe,safety,sage,sail,sake,salad,salary,salt,same,sample,sanction,sand,sandwich,sang,sank,sat,satellite,satisfy,saturday,sauce,saving,saw,scale,scan,scanner,scare,scared,scene,schedule,schema,scheme,scholar,science,scientific,scientist,scope,scout,screen,script,scroll,sculpt,sea,seal,seam,season,seat,secret,secretary,sect,section,sector,secure,security,seed,seek,seeker,seen,self,semi,senate,sender,senior,sense,sensitive,sensor,sentence,separate,september,sequence,series,serious,seriously,servant,serve,server,service,session,set,settle,several,severe,sex,sexual,shade,shadow,shake,shall,shallow,shame,shape,sharp,she,shed,sheep,sheet,shelf,shell,shelter,shield,shift,shine,ship,shirt,shock,shoe,shoot,shore,should,shoulder,shout,shower,shrink,shuffle,shut,shutter,shy,sibling,sick,side,sigh,sight,sign,signal,signature,signed,significant,silence,silent,silk,silly,silver,similar,simple,simply,sin,since,sing,singer,single,sink,sip,sir,sister,sit,sitting,situation,sixth,sixty,skate,sketch,ski,skill,skin,skip,skirt,sky,slam,slap,slave,sleep,sleeve,slice,slide,slight,slightly,slim,slip,slope,slot,slowly,smart,smell,smile,smoke,smooth,snack,snake,snap,snow,so,soap,soar,soccer,social,society,sock,socket,soda,sofa,soft,software,soil,solar,sold,soldier,sole,solely,solid,solo,solution,solve,somebody,somehow,someone,something,somewhere,son,song,sore,soul,sound,soup,sour,source,south,southern,soy,spa,space,spare,spark,speak,speaker,special,species,specific,speech,speed,spell,spend,sphere,spider,spin,spine,spirit,splash,split,spoken,sponsor,spoon,sport,spot,spouse,spread,spring,spy,square,stable,stack,stage,stair,stake,stamp,stand,standard,star,stare,stat,state,statement,static,station,statue,status,stay,steady,steak,steal,steam,steel,steep,steer,stem,step,stereo,stew,stick,stiff,stock,stomach,stone,stood,storm,story,stove,straight,strain,strand,strange,stranger,strategy,straw,strawberry,stream,street,strength,stress,stretch,strict,strike,string,strip,stroke,strong,struck,struct,structure,struggle,student,studio,stuff,stupid,subject,submit,subset,subtle,suburb,subway,succeed,success,successful,such,sudden,suddenly,suffer,sugar,suggest,suggestion,suit,suitable,suite,summary,summer,summit,sun,sunday,sunny,super,supermarket,supply,support,suppose,supreme,surely,surf,surface,surgery,surprise,surprised,surround,survey,survive,suspect,suspend,sustain,swan,swap,swear,sweat,sweater,sweep,sweet,swim,swing,symbol,syntax,system,
tab,tablet,tackle,tactic,tag,tail,talent,talking,tall,tank,tape,target,taste,taught,tax,taxi,teacher,teaching,teammate,tear,tech,technical,technique,technology,teen,teeth,telephone,television,temp,temperature,temple,temporary,tenant,tend,tender,tennis,tension,tent,term,terminal,terrace,terrible,terror,testify,texture,than,theater,theatre,their,theirs,them,theme,themselves,theory,therapy,thereby,therefore,thermal,these,thesis,thick,thief,thin,thing,think,thirsty,thirteen,thirty,though,thought,thousand,thread,threat,throat,throne,through,throughout,throw,thumb,thursday,thus,tick,ticket,tide,tidy,tie,tied,tier,tiger,tight,tile,till,tilt,timber,timing,tin,tiny,tip,tire,tired,tissue,title,to,toast,tobacco,toe,together,toilet,token,told,toll,tomato,tomb,ton,tone,tongue,too,tool,tooth,topic,torch,tore,torn,toss,totally,touch,tough,tour,tourist,toward,towards,towel,tower,toy,track,trade,tradition,traditional,traffic,tragedy,trail,trait,transfer,transform,transit,translate,translation,transport,trap,trash,tray,treat,treatment,treaty,tree,trek,trend,trial,triangle,tribe,trick,trigger,trim,trio,triple,triumph,troop,tropical,trouble,trousers,truck,truly,trunk,trust,truth,trying,tub,tube,tuck,tuesday,tug,tuition,tune,tunnel,turkey,turning,turtle,twelve,twenty,twice,twin,twist,type,typical,
ugly,ultimate,umbrella,unable,uncle,under,understand,unfair,unfold,unfortunately,uniform,union,unique,unit,unite,united,unity,universe,university,unix,unknown,unless,unlike,unlikely,unlock,unpack,until,unusual,up,upload,upon,upper,upset,urban,urge,urgent,us,usage,used,useful,usual,usually,utility,
vacant,vacation,vacuum,vague,vain,valid,valley,valuable,value,van,vanish,variety,various,vary,vase,vast,vegetable,vehicle,veil,vein,vendor,venture,venue,verb,verbal,verify,version,versus,vertical,vessel,vest,vet,veteran,veto,via,viable,vice,victim,victor,victory,viewer,village,vine,violate,violent,violin,virtual,virtue,virus,visa,visible,vision,visit,visitor,visual,vital,vitamin,vivid,vocabulary,vocal,void,volume,volunteer,vote,voter,vow,
wage,waiver,wake,walk,walker,wall,wallet,wander,wanted,war,ward,warden,warm,warmth,warning,warp,warrant,wars,wash,wasp,waste,watch,wave,wax,weak,wealth,weapon,wear,weather,weaver,website,wed,wedding,wednesday,weed,weekly,weigh,weight,weird,weld,welfare,went,west,western,wet,whale,whatever,wheat,wheel,whereas,whereby,whether,which,while,whilst,whip,whisper,white,whole,wholly,whom,whose,wicked,wide,widely,widget,widow,width,wife,wig,wild,willing,win,wind,window,wine,wing,wink,winner,winter,wipe,wire,wisdom,wise,wit,within,without,witness,wizard,woke,wolf,woman,women,won,wonder,wonderful,wood,wooden,wool,wore,worker,world,worm,worn,worry,worse,worst,worth,worthy,would,wound,wow,wrap,wrist,writer,writing,written,wrong,
yard,yarn,yeah,yell,yellow,yet,yield,yoga,young,yours,yourself,youth,
zenith,zero,zest,zip,zodiac,zombie,zone,zoning,zoo,zoom
"""
}
