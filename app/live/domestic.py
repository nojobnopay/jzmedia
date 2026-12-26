"""Domestic HLS candidates and external broadcaster pages for the live guide."""

from . import catalog


# Opened by the viewer's browser only. Never turn a web page or its temporary
# media URLs into a playlist entry, a network permission or a playback session.
OFFICIAL_PAGES = (
    {"name": "临安综合", "url": "https://web.guangdianyun.tv/tv/2747?uin=3568",
     "aliases": ["浙江杭州临安综合", "临安电视台"]},
    {"name": "杭州综合", "url": "https://tv.hoolo.tv/",
     "aliases": ["浙江杭州综合", "杭州一套", "HTV-1"]},
    {"name": "杭州西湖明珠", "url": "https://tv.hoolo.tv/xhmz/",
     "aliases": ["浙江杭州西湖明珠", "杭州二套", "HTV-2"]},
    {"name": "杭州生活", "url": "https://tv.hoolo.tv/hzsh/",
     "aliases": ["浙江杭州生活", "杭州三套", "HTV-3"]},
    {"name": "杭州影视", "url": "https://tv.hoolo.tv/utv/",
     "aliases": ["浙江杭州影视", "杭州四套", "HTV-4"]},
    {"name": "杭州青少·体育", "url": "https://tv.hoolo.tv/hzse/",
     "aliases": ["浙江杭州青少体育", "杭州五套", "杭州少儿", "HTV-5"]},
    {"name": "苏州新闻综合", "url": "https://www.csztv.com/zhibo1.shtml",
     "aliases": ["苏州一套", "苏州新闻", "苏州电视台"]},
    {"name": "苏州社会经济", "url": "https://www.csztv.com/zhibo2.shtml",
     "aliases": ["苏州二套", "苏州经济"]},
    {"name": "苏州文化生活", "url": "https://www.csztv.com/zhibo3.shtml",
     "aliases": ["苏州三套", "苏州文化"]},
    {"name": "苏州生活资讯", "url": "https://www.csztv.com/zhibo4.shtml",
     "aliases": ["苏州五套", "苏州资讯"]},
)


# Never derive extra hosts or channel codes from the network. The first set
# shares one delivery network and cannot supply independent failover by itself.
_CCTV = (1, 13, 2, 3, 4, 7, 8, 9, 10, 11, 12, 14, 15, 17)
_SATELLITE = (
    ("湖南", "HUNAN"), ("江苏", "JIANGSU"), ("浙江", "ZHEJIANG"),
    ("东方", "DONGFANG"), ("广东", "GUANGDONG"), ("安徽", "ANHUI"),
    ("深圳", "SHENZHEN"), ("山东", "SHANDONG"), ("四川", "SICHUAN"),
    ("湖北", "HUBEI"), ("河北", "HEBEI"), ("天津", "TIANJIN"),
    ("东南", "DONGNAN"), ("辽宁", "LIAONING"), ("江西", "JIANGXI"),
    ("云南", "YUNNAN"), ("甘肃", "GANSU"), ("重庆", "CHONGQING"),
    ("黑龙江", "HEILONGJIANG"), ("广西", "GUANGXI"), ("贵州", "GUIZHOU"),
    ("海南", "HAINAN"), ("吉林", "JILIN"), ("陕西", "SHANXI"),
)
# Keep previously published HTTP URLs stable (line IDs include the URL).
# These additional feeds were verified over HTTPS. The 5+ key has no HQ suffix.
_HTTPS_FEEDS = (
    ("CCTV-5", "CCTV-5-HQ", 1080),
    ("CCTV-5+", "CCTV-5PLUS", 1080),
    ("CCTV-6", "CCTV-6-HQ", 1080),
    ("北京卫视", "BEIJING-HQ", 1080),
    ("河南卫视", "HENAN-HQ", 1080),
    ("金鹰卡通", "JINYING", 576),
    ("北京卡酷少儿", "KAKU", 576),
)
_REGIONAL = (
    ("浙江卫视 (720p)", "http://ali-xwl.cztv.com/live/channel01720Plxw.m3u8"),
    ("浙江卫视 (1080p)", "https://ali-xwl.cztv.com/live/channel011080Plxw.m3u8"),
    # The UHD schedule may differ. Do not switch programmes on a quality change.
    ("浙江卫视 4K (2160p)", "https://ali-xwl.cztv.com/live/channel4k2160p.m3u8"),
    ("河北卫视 (540p)", "http://event.pull.hebtv.com/jishi/weishi_tingyun.m3u8"),
    ("甘肃卫视 (720p)", "https://live.gstv.com.cn/live/oxfhvoy.m3u8"),
    ("内蒙古蒙语卫视", "http://play1-qk.nmtv.cn/live/1769652018126032.m3u8"),
    ("西藏藏语卫视", "https://live.vtibet.cn/live/ZYWS20261016.stream.m3u8"),
    ("江宁综合", "https://jiangning-tv-playing-t.cm.jstv.com/jiangning-tv/jnxwzh.m3u8"),
    ("广州综合", "https://tencentplaybusiness.gztv.com/live/zonghes.m3u8"),
    ("赤峰新闻综合", "http://play1-qk.nmtv.cn/live/1735546697341033.m3u8"),
    ("东莞新闻综合", "https://stream.sun0769.com/dgrtv1/mp4tv1_800/index.m3u8"),
    ("绍兴文化影视", "http://live.shaoxing.com.cn/video/s10001-sxtv3/index.m3u8"),
    ("绍兴新闻综合", "http://live.shaoxing.com.cn/video/s10001-sxtv1/index.m3u8"),
    ("宜昌综合", "https://liveplay.ycrmt.cn/sxgd/zhpd.m3u8"),
    ("宜昌旅游生活", "https://liveplay.ycrmt.cn/sxgd/lysh.m3u8"),
    ("武进新闻", "https://live.wjyanghu.com/live/CH1.m3u8"),
    ("武进生活", "https://live.wjyanghu.com/live/CH2.m3u8"),
    ("上虞新闻综合", "https://l.cztvcloud.com/channels/lantian/SXshangyu1/720p.m3u8"),
    ("上虞文化影视", "https://l.cztvcloud.com/channels/lantian/SXshangyu3/720p.m3u8"),
    ("内蒙古文体娱乐 (1080p)", "https://play1-qk.nmtv.cn/live/1769652136365000.m3u8"),
    ("清河经济综艺 (1080p)", "https://jwcdnqx.hebyun.com.cn/live/qinghe1/1500k/tzwj_video.m3u8"),
    ("平泉影视 (720p)", "https://jwcdnqx.hebyun.com.cn/live/pqys/1500k/tzwj_video.m3u8"),
)

# Keep the existing education channel ID and share IDs with the optional
# iptv-org directory when it supplies another line for the same channel.
_ZHEJIANG_HD = (
    ("02", "QianjiangChannel", "浙江钱江都市"),
    ("03", "ZhejiangEconomicChannel", "浙江经济生活"),
    ("04", "ZhejiangEducationTechnologyChannel", "浙江教科影视"),
    ("06", "ZhejiangMinshengLeisure", "浙江民生休闲"),
    ("07", "ZhejiangNewsChannel", "浙江新闻"),
    ("08", "ZhejiangChildrensChannel", "浙江少儿"),
    ("10", "ZhejiangInternationalChannel", "浙江国际"),
)


# Hints from sampled H.264/AAC streams. Player feedback supersedes these
# estimates. Leave the rest unknown rather than assuming HQ means 1080p.
_HEIGHTS = {"CCTV-1": 1080, "CCTV-13": 1080, "HUNAN": 1080, "JIANGSU": 1080,
            "ZHEJIANG": 1080, "HEBEI": 1080, "GANSU": 576}


def regional_playlist():
    # Keep names and group-title identical to the original files. They are part
    # of the local channel identity, including favorites and watch history.
    suzhou = "https://live-auth.51kandianshi.com/szgd/csztv"
    xiaoshan = "http://l.cztvcloud.com/channels/lantian/SXxiaoshan"
    lines = ["#EXTM3U"]
    for code, title, height in (
        ("1", "苏州新闻综合", 1080), ("2", "苏州社会经济", 1080),
        ("3", "苏州文化生活", 720), ("4", "苏州电影娱乐信息", 720),
        ("5", "苏州生活资讯", 720), ("4k_hd", "苏州4K 影像长廊", 720),
        ("4k_4k", "苏州4K 影像长廊", 2160),
    ):
        lines.extend((f'#EXTINF:-1 group-title="苏州",{title} ({height}p)', f"{suzhou}{code}.m3u8"))
    for code in (1, 2):
        lines.extend(('#EXTINF:-1 group-title="杭州",杭州萧山综合 (720p)', f"{xiaoshan}{code}/720p.m3u8"))
    return catalog.parse("\n".join(lines).encode())


def playlist():
    lines = ["#EXTM3U"]
    for name, url in _REGIONAL:
        lines.extend((f"#EXTINF:-1,{name}", url))
    for code, station, name in _ZHEJIANG_HD:
        lines.extend((f'#EXTINF:-1 tvg-id="{station}.cn",{name} (1080p)',
                      f"https://ali-xwl.cztv.com/live/channel{code}1080Plxw.m3u8"))
    codes = [(f"CCTV-{n}", f"CCTV-{n}") for n in _CCTV]
    codes.extend((name + "卫视", code) for name, code in _SATELLITE)
    host = "shangyan-livod-cdn.cmsrict.com/gitv_live"
    for name, code in codes:
        key = f"G_{code}-HQ"
        if code in _HEIGHTS:
            name += f" ({_HEIGHTS[code]}p)"
        lines.extend((f"#EXTINF:-1,{name}", f"http://{host}/{key}/{key}.m3u8"))
    for name, code, height in _HTTPS_FEEDS:
        key = f"G_{code}"
        lines.extend((f"#EXTINF:-1,{name} ({height}p)", f"https://{host}/{key}/{key}.m3u8"))
    return catalog.parse("\n".join(lines).encode())
