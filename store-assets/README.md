# 商店素材包（v4.52，scripts/gen_icons.py 生成，勿手改图）
- icon-512.png：512x512 商店图标（无透明、无圆角、无阴影，主体在安全区内）
- feature-graphic-1024x500.png：1024x500 主图（<1MB，文字在中心安全区）
- 应用内：adaptive 三层矢量 res/drawable/ic_launcher_{background,foreground,monochrome}.xml，
  mipmap-anydpi-v26（adaptive）/ v33（+monochrome 主题图标），legacy 五档方/圆 PNG 回退。
- 几何：108 画布，拱门 x36-72/y34-80、金菱中心(54,60)，全在 66dp 安全圆内；配色采样旧图标。
- 未备（外部依赖）：targetSdk36（本地无 android-36 平台）、AAB 正式签名（upload key 未授权）。
- preview-masks.png：圆/方圆/方遮罩+单色主题图标本地预览（真机启动器仍待验）。
- 商店页未备清单（上架时补）：应用截图（手机至少2张）、隐私政策URL、数据安全表单、内容分级问卷、短/长描述文案。
