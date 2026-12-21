-- 只修复已经建单的请求，保留限购集合和归属关系。订单号是长整数，不能转为 Lua 浮点数比较。
local recorded = redis.call('HGET',KEYS[3],ARGV[2])
if recorded then return tonumber(recorded) end
if redis.call('HGET',KEYS[2],ARGV[1]) ~= ARGV[2] then return -1 end
local raw = redis.call('GET',KEYS[1])
-- Redis 丢失、格式异常或已经达到数据库余量时不能猜测库存，留在待核对状态。
if not raw or not string.match(raw,'^%d+$') or tonumber(raw)>=tonumber(ARGV[3]) then return -1 end
local before = redis.call('INCR',KEYS[1])-1
redis.call('HSET',KEYS[3],ARGV[2],tostring(before))
return before
