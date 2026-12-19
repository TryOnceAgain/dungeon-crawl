# 素材出处与许可（CREDITS）

## v1.7.2 起使用的像素素材

- **0x72 Dungeon Tileset II（v1.2 图集）** —— 作者 0x72（https://0x72.itch.io/dungeontileset-ii）
  - 许可：**CC0 1.0**（公共领域奉献，可商用、可修改，无署名义务；此处署名仅为致谢与留痕）
  - 使用方式：整张 512×512 图集以 `sprites.png` 放入 `app/src/main/res/drawable-nodpi/`，
    运行时切帧使用。覆盖：主角 knight_m / elf_m / wizzard_m（v2.3 起另用 wizzard_f 行帧
    经运行时深紫染色作第 4 角色「刺客」的暗影变体——同图集同许可，染色为程序处理、未改素材文件；
    v3.5 起另用 elf_f 行帧经运行时青灰染色作第 5 角色「唤魂者」——图集 6 行角色至此全数占用；
    v3.23 起第 6 角色「炼金术士」无空行可用，复用 wizzard_m 行帧经运行时黄铜绿染色作变体——
    同图集同许可，染色为程序处理、未改素材文件；
    v3.24 起第 15 层中 Boss「深渊守望者」复用 big_demon 行帧经运行时深青染色作变体——
    同图集同许可，染色为程序处理、未改素材文件；
    唤魂者的骷髅盟友复用怪物 skelet 行帧 + 程序绘制的青光环底标区分敌我）、怪物 swampy / goblin / skelet /
    orc_warrior / ogre / big_demon / chort / masked_orc / necromancer（v2.4 起另启用此前未用的
    orc_shaman 行作「治疗祭司」——同图集同许可、原帧直用）、地砖 floor_1..8、
    墙体 wall_top_mid / wall_mid、门 doors_leaf_closed / doors_leaf_open、楼梯 floor_ladder、
    宝箱 chest_full/empty_open_anim、木箱 crate、药水 flask_red / flask_big_blue、
    金币 coin_anim、红心 ui_heart_full。
  - 帧坐标依据作者 `tiles_list_v1.txt` 与本地图集逐项核验，映射表存档于
    `~/workspace/research/pixel-assets/ASSET-MAP.md`。

其余画面（自爆怪、防具/武器掉落图标、商人、HUD、小地图等）为本工程 Canvas 矢量手绘，无第三方素材。

## v1.9.0 起使用的序列帧特效

- **pixelfx** —— 作者 Patch（patch-gg）与 Hugo Duprez（https://github.com/patch-gg/pixelfx，锁定 commit 5294518）
  - 许可：**MIT**。注：仓库内部分特效改编自 Hugo Duprez 的 Sprite Fusion（同为 MIT），
    本节署名一并覆盖；画廊字体 Patch Pixel 不在 MIT 范围内，本工程未使用该字体。
  - 使用方式：官方工具 `tools/render.mjs --sheet --no-actor` 导出透明 PNG 图集，
    再经裁有效帧段 + 15fps + PNG 调色板量化瘦身，打包为 `res/drawable-nodpi/fx_*.png`，
    运行时由 FxPlayer 切片播放。接入的特效（pixelfx id → 本工程资源）：
    impacts/hit-spark → fx_hit_spark（命中）、impacts/crit-hit → fx_crit_hit（暴击）、
    spawn/poof → fx_poof（小怪死亡）、spawn/disintegrate 后段 → fx_disintegrate（精英/Boss 死亡）、
    explosions/small-explosion 爆点段 → fx_explosion（自爆/爆裂）、
    pickups/loot-beam（换金色板）→ fx_chest（开箱光柱）、ui/level-up 光柱段 → fx_level_up（升级）、
    impacts/ground-slam → fx_ground_slam（Boss 登场）、holy/heal-aoe → fx_heal（治疗）、
    holy/divine-shield → fx_divine_shield（圣盾）、fire/meteor 落点段 → fx_meteor（陨星）、
    impacts/hit-spark（换 ember 橙色板）→ fx_forge_spark（锻造）。

## v4.64 防具/武器图标

- 防具与武器图标为本工程程序化组合矢量绘制（`DropIcons.kt`：槽位轮廓 ×
  品质材质色 × 套装纹样 × 强化金点），无第三方素材、无许可风险。
- 本版评估过外部 CC0 像素素材路线（OpenGameArt 等）：五模型评审团一致选
  程序化组合——逐件核许可、风格统一与小尺寸可辨识成本高，且外部素材难以
  表达「每件独立」（套装/品质/强化组合）。故未引入外部素材；既有 0x72
  DungeonTileset II（CC0）怪物/地砖素材口径不变（见上文）。

## 音频（程序合成，无第三方素材）

- 全部音效与 BGM 由本工程 `scripts/gen_audio.py` 程序合成（正弦/三角/锯齿波 +
  噪声打击乐层），无外部采样、无版权问题。v4.76 新增场景三轨
  `bgm_menu`（菜单/营地）/ `bgm_elite`（精英房）/ `bgm_boss`（Boss 战），
  与既有五主题轨同为 48 秒无缝循环。
