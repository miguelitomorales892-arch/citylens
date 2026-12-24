-- Read only. Never create a turn, extend a session, or return stored business data.
local login, turn = KEYS[1], KEYS[2]
local user, owner, tid, attempt, expected = unpack(ARGV)
if redis.call('HGET', login, 'id') ~= user then return 0 end
local t = redis.call('HMGET', turn, 'owner', 'attempt', 'sid', 'epoch', 'version', 'state', 'deadline')
if t[1] ~= owner or t[2] ~= attempt or t[6] ~= expected then return 0 end
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
if now >= tonumber(t[7]) then return 0 end
local s = redis.call('HMGET', 'agent:v2:session:' .. t[3], 'owner', 'epoch', 'version', 'running', 'last')
if s[1] ~= owner or s[2] ~= t[4] or s[3] ~= t[5] or s[5] ~= tid then return 0 end
if expected == 'processing' and s[4] ~= tid then return 0 end
return 1
