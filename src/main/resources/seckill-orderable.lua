-- 每张券传入活动、库存两个键，按原顺序返回 0 或 1。一次读取整家店的秒杀入口，
-- 避免每张券发起多次网络请求。这里仅读取活动条件，不扣库存，也不判定具体用户资格。
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
local flags = {}
for i = 1, #KEYS, 2 do
    -- 和下单脚本共用 Redis 时间与闭区间。单个键缺失或类型异常只关闭对应券，
    -- 不让一张损坏的活动影响同店的其他券。
    local activity = redis.pcall('HMGET', KEYS[i], 'state', 'begin', 'end')
    local stock = redis.pcall('GET', KEYS[i + 1])
    local start, finish = tonumber(activity[2]), tonumber(activity[3])
    local remaining = type(stock) == 'string' and tonumber(stock)
    local active = activity[1] == 'ACTIVE' and start and finish
        and start <= now and now <= finish and remaining and remaining > 0
    flags[#flags + 1] = active and 1 or 0
end
return flags
