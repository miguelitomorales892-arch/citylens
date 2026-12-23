-- Single Redis database used by CityLens. The login hash already belongs to the site.
-- No raw login token, message or tool response is copied into the assistant namespace.
local login, turn, seen = KEYS[1], KEYS[2], KEYS[3]
local step, user, owner, tid = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local digest, sid, expected = ARGV[5], ARGV[6], ARGV[7]
local op, argument, attempt, newSession = ARGV[8], ARGV[9], ARGV[10], ARGV[11]
local filters, listing = ARGV[12], ARGV[13]
local ttl = 1800
local nowParts = redis.call('TIME')
local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
local prefix = 'agent:v2:'
local function sessionKey(id) return prefix .. 'session:' .. id end
local function fresh(id)
    local issued = tonumber(string.sub(id, 1, 13))
    return issued >= now - 300000 and issued <= now + 30000
end
local function save(key, ...)
    redis.call('HSET', key, ...)
    redis.call('EXPIRE', key, ttl)
end
local function reply(state, rid, session, version, result, location, profile, order)
    local saved = {'', ''}
    if state == 'execute' or (state == 'completed' and result == 'discover') then
        saved = redis.call('HMGET', sessionKey(session), 'filters', 'listing')
    end
    return table.concat({state, rid, session, version, result or '',
                         location or '0', profile or '0', order or '', saved[1] or '', saved[2] or ''}, '|')
end

if redis.call('HGET', login, 'id') ~= user then return '401' end
-- A queued grant must not mutate permissions after the confirmation budget expires.
if step == 'begin' and op == 'grant' and now >= tonumber(ARGV[14]) then return '503' end

-- Both GET and POST replays follow the same path. Check identity and digest before
-- looking at the current version, because a successful turn advances the version.
if redis.call('EXISTS', turn) == 1 then
    local t = redis.call('HMGET', turn, 'owner', 'digest', 'sid', 'attempt', 'version',
                         'state', 'outcome', 'epoch', 'deadline')
    if t[1] ~= owner then return '404' end
    if step == 'begin' and t[2] ~= '' and digest ~= t[2] then return '409' end
    if step == 'commit' and attempt ~= t[4] then return '409' end
    sid = t[3]
    local function expired()
        return reply('expired', t[4], sid, t[5])
    end
    if t[6] == 'expired' then return expired() end
    if t[7] == 'clear' then return reply('completed', t[4], sid, t[5], 'clear') end
    local key = sessionKey(sid)
    local s = redis.call('HMGET', key, 'owner', 'version', 'epoch', 'location',
                         'profile', 'running', 'selectedTurn', 'order')
    if s[1] ~= owner or s[3] ~= t[8] then return expired() end
    if t[6] == 'completed' then
        if (t[7] == 'discover' or t[7] == 'diagnosis') and s[2] ~= t[5] then return expired() end
        if (t[7] == 'selected' or t[7] == 'diagnosis') and s[7] ~= tid then return expired() end
        redis.call('EXPIRE', key, ttl)
        return reply('completed', t[4], sid, t[5], t[7], s[4], s[5],
                     (t[7] == 'selected' or t[7] == 'diagnosis') and s[8] or '')
    end
    if s[6] ~= tid or s[2] ~= t[5] or now >= tonumber(t[9]) then
        redis.call('HSET', turn, 'state', 'expired')
        if s[6] == tid then redis.call('HDEL', key, 'running', 'deadline') end
        return expired()
    end
    if step ~= 'commit' then
        return reply('processing', t[4], sid, t[5], '', s[4], s[5])
    end
    -- Commit and authorization checks are one operation. A denied tool read consumes
    -- its turn but does not advance the visible version or replace old references.
    redis.call('HDEL', key, 'running', 'deadline')
    local version = s[2]
    if op ~= 'denied' and op ~= 'limited' then
        version = redis.call('HINCRBY', key, 'version', 1)
        redis.call('HDEL', key, 'selectedTurn', 'order')
        -- Store only whitelisted public conditions and the ordered reference set.
        -- The submitted position is bound into the keyed digest, never stored.
        redis.call('HDEL', key, 'listing')
        if op == 'discover' then
            redis.call('HSET', key, 'filters', filters, 'listing', listing)
        end
        if op == 'selected' or op == 'diagnosis' or (op == 'discover' and argument ~= '') then
            redis.call('HSET', key, 'selectedTurn', tid, 'order', argument)
        end
        redis.call('EXPIRE', key, ttl)
    end
    save(turn, 'state', 'completed', 'outcome', op, 'version', version)
    return reply('completed', t[4], sid, version, op, s[4], s[5])
end

if step == 'get' then return '404' end
-- Missing receipt after registration must never cause another paid inference.
if step ~= 'begin' or redis.call('EXISTS', seen) == 1 or not fresh(tid) then
    return '409'
end
local function receipt(id, version, state, outcome, epoch, due)
    redis.call('SET', seen, '1', 'EX', 360)
    save(turn, 'owner', owner, 'digest', digest, 'sid', id, 'attempt', attempt,
         'version', version, 'state', state, 'outcome', outcome,
         'epoch', epoch, 'deadline', due)
end

-- A first message can still be in flight when the browser asks to clear it.
-- Fence the older ID even if that POST has not reached Redis yet.
if op == 'clear' and sid == '' then
    local target = prefix .. 'turn:' .. argument
    if redis.call('EXISTS', target) == 0 then
        if not fresh(argument) then return '409' end
        -- A surviving marker means the receipt was lost. We cannot identify
        -- its session to clear it. Otherwise fence even a lost tombstone.
        if not redis.call('SET', prefix .. 'seen:' .. argument, '1', 'NX', 'EX', 360) then
            return '409'
        end
        save(target, 'owner', owner, 'digest', '', 'sid', newSession, 'attempt', attempt,
             'version', 0, 'state', 'expired')
        receipt(newSession, 0, 'completed', 'clear', 0, 0)
        return reply('completed', attempt, newSession, 0, 'clear')
    end
    if redis.call('HGET', target, 'owner') ~= owner then return '404' end
    sid = redis.call('HGET', target, 'sid')
    expected = redis.call('HGET', target, 'version')
    if redis.call('HGET', sessionKey(sid), 'last') ~= argument then return '409' end
end
local initial = sid == ''
if initial then sid, expected = newSession, '0' end
local key = sessionKey(sid)
if initial then
    save(key, 'owner', owner, 'version', '0', 'epoch', '0', 'location', '0', 'profile', '0')
end
local s = redis.call('HMGET', key, 'owner', 'version', 'epoch', 'location',
                     'profile', 'running', 'deadline')
if not s[1] then return '409' end
if s[1] ~= owner then return '404' end
if s[2] ~= expected then return '409' end
if op == 'clear' then
    redis.call('DEL', key)
    receipt(sid, tonumber(expected)+1, 'completed', 'clear', 0, 0)
    return reply('completed', attempt, sid, tonumber(expected)+1, 'clear')
end
if op ~= 'revoke' and s[6] and now < tonumber(s[7]) then return '409' end
if op == 'grant' or op == 'revoke' then
    -- Revoke supersedes an in-flight response and invalidates all older receipts.
    redis.call('HDEL', key, 'running', 'deadline', 'selectedTurn', 'order', 'listing')
    redis.call('HSET', key, argument, op == 'grant' and '1' or '0', 'last', tid)
    local version = redis.call('HINCRBY', key, 'version', 1)
    local epoch = redis.call('HINCRBY', key, 'epoch', 1)
    redis.call('EXPIRE', key, ttl)
    receipt(sid, version, 'completed', op, epoch, 0)
    return reply('completed', attempt, sid, version, op,
                 redis.call('HGET', key, 'location'), redis.call('HGET', key, 'profile'))
end
local deadline = now + 8000
save(key,'running',tid,'last',tid,'deadline',deadline)
receipt(sid, expected, 'processing', '', s[3], deadline)
return reply('execute', attempt, sid, expected, '', s[4], s[5], redis.call('HGET', key, 'order'))
