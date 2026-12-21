-- CityLens · MySQL 8
-- 在新的空数据库中初始化。由应用首次启动时执行 Flyway 增量迁移。
-- 商户、坐标、街区、人物、笔记和券均为虚构示例。
SET NAMES utf8mb4;

CREATE TABLE `tb_blog` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `shop_id` bigint NOT NULL,
  `user_id` bigint UNSIGNED NOT NULL,
  `title` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `images` varchar(2048) NOT NULL,
  `content` varchar(2048) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  `liked` int UNSIGNED NULL DEFAULT 0,
  `comments` int UNSIGNED NULL DEFAULT NULL,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_blog_comments` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id` bigint UNSIGNED NOT NULL,
  `blog_id` bigint UNSIGNED NOT NULL,
  `parent_id` bigint UNSIGNED NOT NULL,
  `answer_id` bigint UNSIGNED NOT NULL,
  `content` varchar(255) NOT NULL,
  `liked` int UNSIGNED NULL DEFAULT NULL,
  `status` tinyint UNSIGNED NULL DEFAULT NULL,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_follow` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint UNSIGNED NOT NULL,
  `follow_user_id` bigint UNSIGNED NOT NULL,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_seckill_voucher` (
  `voucher_id` bigint UNSIGNED NOT NULL,
  `stock` int NOT NULL,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `begin_time` timestamp NOT NULL,
  `end_time` timestamp NOT NULL,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`voucher_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_shop` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `name` varchar(128) NOT NULL,
  `type_id` bigint UNSIGNED NOT NULL,
  `images` varchar(1024) NOT NULL,
  `area` varchar(128) NULL DEFAULT NULL,
  `address` varchar(255) NOT NULL,
  `x` double NOT NULL,
  `y` double NOT NULL,
  `avg_price` bigint UNSIGNED NULL DEFAULT NULL,
  `sold` int UNSIGNED NOT NULL,
  `comments` int UNSIGNED NOT NULL,
  `score` int UNSIGNED NOT NULL,
  `open_hours` varchar(32) NULL DEFAULT NULL,
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  INDEX `idx_shop_type`(`type_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_shop_type` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `name` varchar(32) NULL DEFAULT NULL,
  `icon` varchar(255) NULL DEFAULT NULL,
  `sort` int UNSIGNED NULL DEFAULT NULL,
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_user` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `phone` varchar(11) NOT NULL,
  `password` varchar(128) NULL DEFAULT '',
  `nick_name` varchar(32) NULL DEFAULT '',
  `icon` varchar(255) NULL DEFAULT '',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE INDEX `uq_user_phone`(`phone`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_user_info` (
  `user_id` bigint UNSIGNED NOT NULL,
  `city` varchar(64) NULL DEFAULT '',
  `introduce` varchar(128) NULL DEFAULT NULL,
  `fans` int UNSIGNED NULL DEFAULT 0,
  `followee` int UNSIGNED NULL DEFAULT 0,
  `gender` tinyint UNSIGNED NULL DEFAULT 0,
  `birthday` date NULL DEFAULT NULL,
  `credits` int UNSIGNED NULL DEFAULT 0,
  `level` tinyint UNSIGNED NULL DEFAULT 0,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_voucher` (
  `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
  `shop_id` bigint UNSIGNED NULL DEFAULT NULL,
  `title` varchar(255) NOT NULL,
  `sub_title` varchar(255) NULL DEFAULT NULL,
  `rules` varchar(1024) NULL DEFAULT NULL,
  `pay_value` bigint UNSIGNED NOT NULL,
  `actual_value` bigint NOT NULL,
  `type` tinyint UNSIGNED NOT NULL DEFAULT 0,
  `status` tinyint UNSIGNED NOT NULL DEFAULT 1,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `tb_voucher_order` (
  `id` bigint NOT NULL,
  `user_id` bigint UNSIGNED NOT NULL,
  `voucher_id` bigint UNSIGNED NOT NULL,
  `pay_type` tinyint UNSIGNED NOT NULL DEFAULT 1,
  `status` tinyint UNSIGNED NOT NULL DEFAULT 1,
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `pay_time` timestamp NULL DEFAULT NULL,
  `use_time` timestamp NULL DEFAULT NULL,
  `refund_time` timestamp NULL DEFAULT NULL,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 列表按 sort 依次展示。分类图标由页面按分类编号选择。
INSERT INTO tb_shop_type (id, name, icon, sort) VALUES
  (1, '美食', '', 1),
  (2, '音乐', '', 2),
  (3, '花艺', '', 3),
  (10, '手作', '', 4),
  (5, '咖啡', '', 5),
  (6, '烘焙', '', 6),
  (7, '亲子', '', 7),
  (8, '茶饮', '', 8),
  (9, '书店', '', 9),
  (4, '运动', '', 10);

-- 人均价以元为单位，评分为十分之一个星级单位。经纬度仅用于附近门店演示。
INSERT INTO tb_shop
  (id, name, type_id, images, area, address, x, y, avg_price, sold, comments, score, open_hours)
VALUES
  (1, '雾屿山椒火锅', 1, '/assets/places/hotpot.svg', '浮灯里', '照水巷 12 号', 120.1581, 30.2514, 86, 723, 186, 49, '11:00–23:00'),
  (2, '海盐方窗茶餐厅', 1, '/assets/places/tea.svg', '浮灯里', '照水巷 26 号', 120.1594, 30.2521, 48, 508, 112, 46, '08:00–21:30'),
  (3, '青瓦寿司屋', 1, '/assets/places/sushi.svg', '晚桨桥', '蓝鹭街 7 号', 120.1648, 30.2497, 92, 372, 97, 48, '11:30–21:00'),
  (4, '晚潮手打面', 1, '/assets/places/noodles.svg', '晚桨桥', '蓝鹭街 18 号', 120.1657, 30.2485, 26, 921, 313, 47, '07:00–20:30'),
  (5, '橘炭果木烤肉', 1, '/assets/places/grill.svg', '桐叶市', '橘子弄 32 号', 120.1684, 30.2591, 108, 252, 82, 46, '16:30–23:30'),
  (6, '薄荷舟清汤火锅', 1, '/assets/places/hotpot.svg', '石榴埠', '晴帆路 15 号', 120.1642, 30.2648, 69, 202, 56, 44, '10:30–22:00'),
  (7, '拂晓浇头面馆', 1, '/assets/places/noodles.svg', '桐叶市', '橘子弄 9 号', 120.1695, 30.2583, 22, 528, 172, 45, '06:30–14:00'),
  (8, '萤石炭烤小馆', 1, '/assets/places/grill.svg', '栖云坡', '风琴街 36 号', 120.1444, 30.2590, 73, 244, 62, 43, '17:00–23:00'),
  (9, '银鳞回转寿司', 1, '/assets/places/sushi.svg', '石榴埠', '晴帆路 26 号', 120.1659, 30.2650, 58, 451, 133, 45, '11:00–21:30'),
  (10, '唱片云朵 KTV', 2, '/assets/places/music.svg', '浮灯里', '浮灯广场 3 层', 120.1592, 30.2538, 56, 461, 102, 47, '12:00–23:30'),
  (11, '半拍黑胶听音室', 2, '/assets/places/music.svg', '晚桨桥', '蓝鹭街 9 号', 120.1650, 30.2492, 38, 138, 42, 45, '13:00–21:00'),
  (12, '和弦小岛 KTV', 2, '/assets/places/music.svg', '桐叶市', '桐叶市集 2 层', 120.1701, 30.2576, 66, 182, 59, 44, '12:00–23:00'),
  (13, '琴格练习房', 2, '/assets/places/music.svg', '栖云坡', '风琴街 23 号', 120.1436, 30.2578, 45, 114, 38, 43, '09:00–21:00'),
  (14, '石榴埠民谣现场', 2, '/assets/places/music.svg', '石榴埠', '晴帆路 10 号', 120.1627, 30.2643, 89, 304, 77, 46, '18:00–23:30'),
  (15, '朵屿花房', 3, '/assets/places/park.svg', '栖云坡', '云梯巷 2 号', 120.1451, 30.2568, 55, 122, 37, 44, '09:00–19:00'),
  (16, '逆风桨板社', 4, '/assets/places/park.svg', '晚桨桥', '晚桨小码头东侧', 120.1625, 30.2484, 120, 212, 73, 46, '08:00–18:00'),
  (17, '槐影窗边咖啡', 5, '/assets/places/coffee.svg', '浮灯里', '照水巷 3 号', 120.1573, 30.2506, 33, 712, 243, 49, '08:00–19:30'),
  (18, '折角面包局', 6, '/assets/places/bakery.svg', '桐叶市', '橘子弄 13 号', 120.1689, 30.2587, 24, 843, 216, 48, '07:30–19:00'),
  (19, '小星轨绘本馆', 7, '/assets/places/books.svg', '石榴埠', '晴帆路 19 号', 120.1651, 30.2648, 35, 218, 63, 45, '09:30–18:00'),
  (20, '茶沫小渡', 8, '/assets/places/tea.svg', '晚桨桥', '晚桨小码头北侧', 120.1632, 30.2501, 18, 452, 109, 47, '10:00–20:00'),
  (21, '雨线独立书店', 9, '/assets/places/books.svg', '栖云坡', '云梯巷 11 号', 120.1465, 30.2572, 42, 347, 95, 48, '10:00–21:30'),
  (22, '木纹纸坊', 10, '/assets/places/books.svg', '浮灯里', '浮灯广场 1 层', 120.1593, 30.2539, 68, 214, 65, 45, '10:00–18:00');

-- 虚构作者。phone 为不可通过手机号登录校验的唯一占位符。
INSERT INTO tb_user (id, phone, nick_name, icon) VALUES
  (1, 'demo_001', '纸船去散步', '/assets/avatar.svg'),
  (2, 'demo_002', '小碗加葱', '/assets/avatar.svg'),
  (4, 'demo_004', '半格晴天', '/assets/avatar.svg'),
  (5, 'demo_005', '慢速快门', '/assets/avatar.svg');

INSERT INTO tb_user_info (user_id, city, introduce) VALUES
  (1, '杭州', '工作日听歌，周末找一处能坐下看书的窗台。'),
  (2, '杭州', '在小巷里找一碗热腾腾的面。'),
  (4, '杭州', '认真记录每家小店第一盘面包出炉的时间。'),
  (5, '杭州', '沿湖散步，偶尔停下来画一张街景。');

INSERT INTO tb_blog
  (id, shop_id, user_id, title, images, content, liked, comments, create_time)
VALUES
  (4, 4, 2, '九点前来，能赶上第一锅笋片面', '/assets/places/noodles.svg',
   '柜台旁边挂着一块小黑板，每天只写三样浇头。今天是笋片、酱肉和雪菜，我选了前两样，面上再添一勺葱油。靠门的单人座正好能看到师傅拉面。', 84, 0, NOW() - INTERVAL 9 DAY),
  (5, 1, 2, '一半山椒一半菌汤，两个人刚刚好', '/assets/places/hotpot.svg',
   '点小锅就够了。菌汤先下豆皮，山椒那边留给牛肉。最后加一份宽粉，等它把汤汁吸进去。我们五点半到，窗边还剩两张桌子。', 127, 2, NOW() - INTERVAL 7 DAY),
  (6, 10, 1, '藏在唱片墙后面的小包间', '/assets/places/music.svg',
   '从浮灯广场南侧上三楼，看到旧唱片墙后再向左转。小房间有两支麦克风，三个朋友轮流唱也不挤。下午场结束正好去楼下吃饭。', 71, 0, NOW() - INTERVAL 8 DAY),
  (7, 10, 1, '雨天的老歌专场', '/assets/places/music.svg',
   '和朋友约好每人选三首小时候听过的歌。点歌屏有按年份选曲的入口，我们居然从第一首就开始大合唱。', 18, 0, NOW() - INTERVAL 22 HOUR),
  (8, 17, 5, '坐在槐树影子里喝一杯冰拿铁', '/assets/places/coffee.svg',
   '从照水巷拐进来，右手第一扇蓝窗就是。上午十点的阳光刚好落在木桌边，冰块融了一半，杯底还有一点坚果香。想看书可以选里面那排长椅。', 156, 1, NOW() - INTERVAL 4 DAY),
  (9, 18, 4, '盐面包八点出炉，趁热掰开看一看', '/assets/places/bakery.svg',
   '第一盘是原味，第二盘加芝麻。底部烤得焦脆，撕开能闻到奶油香。门边有窄窄一排座位，带一杯豆浆就能吃完一顿早饭。', 114, 0, NOW() - INTERVAL 3 DAY),
  (10, 21, 1, '雨停之前，读完一本薄薄的诗集', '/assets/places/books.svg',
   '二楼最里面有一排旧杂志，楼梯转角摆着本地作者的诗集。坐到雨停，顺手买了两张店主画的街巷明信片。', 103, 0, NOW() - INTERVAL 5 DAY),
  (11, 3, 4, '吧台六个座位，留给慢慢吃的午饭', '/assets/places/sushi.svg',
   '午间小份拼盘里有炙烤的玉子和黄瓜卷。坐在吧台，能看到师傅在每一贯寿司上薄薄刷一层酱汁。', 97, 0, NOW() - INTERVAL 2 DAY),
  (12, 20, 5, '码头边的一杯桂花乌龙', '/assets/places/tea.svg',
   '选了少冰，桂花的香气比想象中清淡。沿着桥边走到北侧长椅，刚好能看见夕阳把水面照成橙色。', 92, 0, NOW() - INTERVAL 36 HOUR),
  (13, 16, 5, '从晚桨桥出发，看清晨的水面', '/assets/places/park.svg',
   '早场的人很少，岸边的芦苇还带着露水。跟着教练绕小码头划了一圈，回来时早餐摊刚摆好。', 80, 0, NOW() - INTERVAL 30 HOUR),
  (14, 5, 2, '果木烤肉，记得给菠萝留个位置', '/assets/places/grill.svg',
   '烤盘边上放几片菠萝，翻面时果汁沿着网格慢慢往下滴。烤好的肉配一片菠萝、一片生菜，刚好一口。', 64, 0, NOW() - INTERVAL 26 HOUR),
  (15, 2, 4, '午后去吃一份热菠萝包', '/assets/places/tea.svg',
   '下午两点以后有小份下午茶，热菠萝包配一杯冻柠茶。临街的方窗可以推开，外面就是一排旧木凳。', 27, 0, NOW() - INTERVAL 12 HOUR);

INSERT INTO tb_blog_comments
  (id, user_id, blog_id, parent_id, answer_id, content, liked, status, create_time)
VALUES
  (1, 4, 5, 0, 0, '菌汤可以单独点一锅吗？', 0, 0, NOW() - INTERVAL 6 DAY),
  (2, 2, 5, 1, 1, '可以，菜单上也有单锅选项。', 0, 0, NOW() - INTERVAL 5 DAY),
  (3, 1, 8, 0, 0, '坐在长椅最靠里的位置，还能看到后院的小花圃。', 0, 0, NOW() - INTERVAL 3 DAY);

-- 金额以分为单位。普通券可直接体验，限时券通过应用发布以同步库存和活动时间。
INSERT INTO tb_voucher
  (id, shop_id, title, sub_title, rules, pay_value, actual_value, type, status)
VALUES
  (1, 1, '双人火锅抵用券', '80 元抵 100 元', '堂食使用，每桌限用一张。', 8000, 10000, 0, 1),
  (2, 1, '小食立减券', '免费领 10 元券', '堂食购买任意锅底可抵扣一份小食，最高抵扣 10 元。', 0, 1000, 0, 1),
  (3, 2, '午后茶点券', '16 元抵 25 元', '下午两点至五点可用，限茶点组合。', 1600, 2500, 0, 1),
  (4, 10, '欢唱两小时', '工作日下午场', '限小包间，请提前预约。', 5900, 8900, 0, 1),
  (5, 17, '咖啡尝鲜券', '任意咖啡减 5 元', '每杯限用一张，手冲系列除外。', 0, 500, 0, 1),
  (6, 18, '面包分享券', '30 元抵 40 元', '仅限当日现烤面包，不能与店内其他优惠同时使用。', 3000, 4000, 0, 1);
