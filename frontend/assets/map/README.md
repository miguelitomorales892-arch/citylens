# 杭州城区离线底图

数据来自 [OpenFreeMap](https://openfreemap.org/)，采用 [© OpenMapTiles](https://openmaptiles.org/) 图层结构。原始地理数据由 [© OpenStreetMap 贡献者](https://www.openstreetmap.org/copyright) 提供。本目录中的派生地图数据按 [Open Database License 1.0 (ODbL)](https://opendatacommons.org/licenses/odbl/1-0/) 提供，可直接下载下面的完整数据文件。应用代码和虚构示例商户独立存放。

| 数据 | 原始 XYZ 瓦片范围（含端点） | 用途 |
| --- | --- | --- |
| [10.json](10.json) | x 852–854，y 420–422 | 杭州及周边概览 |
| [12.json](12.json) | x 3413–3416，y 1685–1687 | 城区路网 |
| [14.json](14.json) | x 13658–13662，y 6744–6747 | 西湖东岸及周边街巷 |

数据取自 OpenFreeMap planet 版本 `20261214_190122_pt`。从矢量瓦片中提取水体、绿地、部分道路和公共地名，按比例简化线段，去除原始要素的其他属性。每个文件按 `x-y` 索引瓦片。路径数组交替存储相对于瓦片左上角的横纵坐标，每边 4096 个单位。标签记录按顺序存放优先级、中文名、横坐标、纵坐标和可选的文字角度。

[底图渲染器](../../scripts/map-base.js) 使用 Web Mercator 投影，放大时复用已有图层。超出详细覆盖范围会改用较低精度图层，超出全部离线数据范围会给出提示。底图无导航、实时路况或定位上报功能。
