-- A lost grant reply is ambiguous. This probe never creates or renews anything.
local user, owner, tid, digest = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local sid, version, scope, attempt = ARGV[5], ARGV[6], ARGV[7], ARGV[8]
if redis.call('HGET', KEYS[1], 'id') ~= user then return '401' end
local clock = redis.call('TIME')
if clock[1] * 1000 + math.floor(clock[2] / 1000) >= tonumber(ARGV[9]) then return '503' end
local turn = redis.call('HMGET', KEYS[2], 'owner', 'digest', 'sid', 'attempt',
                        'version', 'state', 'outcome', 'epoch')
if not turn[1] then return '503' end
if turn[1] ~= owner then return '404' end
if turn[2] ~= digest or turn[3] ~= sid or turn[4] ~= attempt
    or turn[6] ~= 'completed' or turn[7] ~= 'grant' then return '409' end
local expected = version == '-1' and 1 or tonumber(version) + 1
local s = redis.call('HMGET', KEYS[3], 'owner', 'version', 'epoch', 'location',
                     'profile', 'last', 'running')
if s[1] ~= owner or s[2] ~= turn[5] or tonumber(s[2]) ~= expected
    or not s[3] or s[3] ~= turn[8] or s[6] ~= tid or s[7] then return '409' end
if not ((scope == 'location' and s[4] == '1') or (scope == 'profile' and s[5] == '1')) then
    return '409'
end
return table.concat({'completed', attempt, sid, s[2], 'grant', s[4], s[5], '', '', ''}, '|')
