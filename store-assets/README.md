# 商店素材包（v4.89 更新；图标 v4.60 scripts/gen_icons.py 生成，勿手改图）
- icon-512.png：512x512 商店图标（无透明、无圆角、无阴影，主体在安全区内）
- feature-graphic-1024x500.png：1024x500 主图（<1MB，文字在中心安全区；
  v4.89 副行刷新为「八种模式 · 实时动作 · 离线可玩」）
- phone-screenshot-01..08-*.png：手机截图集 8 张，1080x1920 竖屏（v4.89 新增，
  scripts/gen_store_screenshots.py 生成，`--check` 校验规格）：
  01 characters 七位英雄 / 02 modes 多种模式 / 03 dungeon 程序化地牢 /
  04 boss Boss 连战 / 05 world 大地图原野 / 06 craft 合成装备 /
  07 camp 营地故人 / 08 skilltree 角色技能树。
  来源如实标注：画面本体为既有云机（InstaBox）实拍截图（v4.62–v4.87，
  逐张源文件与版本见 gen_store_screenshots.py 的 SHOTS 表），脚本只裁
  状态栏/导航栏并加程序化标题文案与边框，未改游戏画面、非 AI 图。
  缺口：v4.88 新增竞技场模式尚无实拍图（2026-12-19 云机冷却至
  2026-12-20 00:13 CST 未能新拍），截图集未含竞技场画面，02 图中模式
  卡为竞技场加入前的七模式排布；云机恢复后应补拍竞技场并刷新 02/新增一张。
  补拍/目验优先清单（v4.89 国际版审查 P1）：06 craft（v4.62 背包界面，
  含合成入口与稀有装备，最旧优先补拍）、07 camp（v4.65）、04 boss
  （v4.72）三张旧图上架前须对照现行安装包逐张目验界面是否仍一致，
  不一致则补拍替换；其余五张为 v4.81–v4.87 近版实拍。
- 应用内：adaptive 三层矢量 res/drawable/ic_launcher_{background,foreground,monochrome}.xml，
  mipmap-anydpi-v26（adaptive）/ v33（+monochrome 主题图标），legacy 五档方/圆 PNG 回退。
- 几何：108 画布，拱门 x36-72/y34-80、金菱中心(54,60)，全在 66dp 安全圆内；配色采样旧图标。
- 未备（外部依赖）：AAB 正式签名（upload key 未授权；targetSdk36 已于 v4.74 落地）。
- preview-masks.png：圆/方圆/方遮罩+单色主题图标本地预览（真机启动器仍待验）。
- 商店页未备清单（上架时补）：隐私政策URL、数据安全表单、内容分级问卷、
  短/长描述文案、平板截图（如投放平板）、竞技场实拍截图与三张旧图补拍/目验（见上缺口）。
  手机截图已备（本目录 8 张，满足至少 2 张要求）。
