-- 同一邮箱的登录码和绑定码各自限流。一次脚本里替换验证码和失败次数，旧码不能沿用。
local key = KEYS[1]
if ARGV[1] == 'issue' then
    -- 旧码在剩余有效期内可能被转发，即使随机数相同也不能刷新它的有效期。
    if redis.call('HGET', key, 'digest') == ARGV[3] then return -1 end
    if not redis.call('SET', KEYS[2], '1', 'EX', 60, 'NX') then return 0 end
    redis.call('HSET', key, 'owner', ARGV[2], 'digest', ARGV[3], 'attempts', 0)
    redis.call('EXPIRE', key, 120)
    return 1
end
-- 未收到本次邮件时只能撤销这一代验证码。慢请求的失败不能误删后来重发的码。
local owner = redis.call('HGET', key, 'owner')
if not owner or owner ~= ARGV[2] then return 0 end
if redis.call('HGET', key, 'digest') == ARGV[3] then
    redis.call('DEL', key)
    return 1
end
-- 错误输入和计数在 Redis 内原子完成。撤销请求不参与错误计数。
if ARGV[1] == 'verify' and redis.call('HINCRBY', key, 'attempts', 1) >= 5 then
    redis.call('DEL', key)
end
return 0
