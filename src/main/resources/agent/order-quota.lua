-- KEYS 分别是原站查单、助手读取、助手操作。ARGV 是本次读数和是否发起操作。
-- 原站 rate-limit.lua 仍可在同一个整数键上执行 INCR。整个脚本先检查再扣减。
local cost = tonumber(ARGV[1])
local operation = ARGV[2] == '1'
local function counter(key)
    local value = redis.call('GET', key)
    if not value then return 0 end
    if not string.match(value, '^[1-9]%d*$') or redis.call('PEXPIRETIME', key) < 0 then
        return -1
    end
    return tonumber(value)
end

local shared = counter(KEYS[1])
local reads = shared > 0 and counter(KEYS[2]) or 0
local turns = operation and counter(KEYS[3]) or 0
if shared < 0 or reads < 0 or turns < 0 then return -1 end
-- 不移动原站窗口。只剩不足一毫秒时让下一次请求开启新窗口。
if shared > 0 and redis.call('PTTL', KEYS[1]) == 0 then return 0 end
-- 灰度升级中旧助手键可能提前到期。拒绝时也需防止当前窗口稍后重新获得 18 次额度。
-- 只校准已有助手计数的截止点，不修改原站键或扣任何额度。
if reads > 0 then
    local deadline = redis.call('PEXPIRETIME', KEYS[1])
    if redis.call('PEXPIRETIME', KEYS[2]) ~= deadline then
        redis.call('PEXPIREAT', KEYS[2], deadline)
    end
end
-- 返回首个拒绝原因，便于区分原站共享窗口不足和助手自身触顶，不额外读取或扣费。
if shared + cost > 30 then return 2 end
if reads + cost > 18 then return 3 end
if turns >= 3 then return 4 end

if shared == 0 then
    redis.call('SET', KEYS[1], cost, 'PX', 1000)
else
    redis.call('INCRBY', KEYS[1], cost)
end
-- 旧助手可能有独立的截止点。原站窗口仍在时沿用计数并对齐，原站已过期则重新累计。
local deadline = redis.call('PEXPIRETIME', KEYS[1])
redis.call('SET', KEYS[2], reads + cost, 'PXAT', deadline)

-- 操作额度从首次操作起独立计时。共享窗口切换不会额外赠送三次操作。
if operation then
    if turns == 0 then
        redis.call('SET', KEYS[3], 1, 'PX', 1000)
    else
        redis.call('INCR', KEYS[3])
    end
end
return 1
