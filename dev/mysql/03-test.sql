-- Only the isolated migration test may create and drop temporary schemas.
GRANT ALL PRIVILEGES ON `citylens\_media\_upgrade\_test\_%`.* TO 'citylens'@'%';
