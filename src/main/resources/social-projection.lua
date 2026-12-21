-- 同一关系用版本号保护。用十进制长度和字典序比较，避免长整数被 Lua 浮点数截断。
local member,version,active,score,kind = unpack(ARGV)
local old=redis.call('HGET',KEYS[2],member)
if old and (#old>#version or (#old==#version and old>version)) then return 0 end
-- 同版本也允许重写。数据键被淘汰但版本键仍在时，事件重放可以补回缺失的成员。
if kind=='LIKE' then
    if active=='1' then redis.call('ZADD',KEYS[1],score,member)
    else redis.call('ZREM',KEYS[1],member) end
else
    if active=='1' then redis.call('SADD',KEYS[1],member)
    else redis.call('SREM',KEYS[1],member) end
end
redis.call('HSET',KEYS[2],member,version)
return 1
