构建前请把以下两个 jar 放进本目录（git 不追踪它们）：

1. ProjectE-1.20.1-PE1.0.1.jar
   下载：https://www.curseforge.com/minecraft/mc-mods/projecte （或 Modrinth 搜索 ProjectE）

2. tacz-forge-1.20.1-1.2.0-hotfix.jar
   下载：https://www.mcmod.cn/class/8490.html 页面给出的下载源（CurseForge / Modrinth 搜索 TaCZ / Timeless and Classics Guns Zero）

文件名必须与 build.gradle 第 51-52 行引用的一致；若你的文件名不同，
请同步修改 build.gradle 中 compileOnly files('libs/...') 两行。
