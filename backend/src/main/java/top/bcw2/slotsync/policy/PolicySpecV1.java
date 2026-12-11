package top.bcw2.slotsync.policy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/// 策略 spec v1 解析与校验（policy-spec-v1.md §1/§3）。
///
/// 规则：`v` 必须为 1；`retention` 下全部字段必传，缺失/类型错误/枚举外 → {@link PolicyValidationException}。
public final class PolicySpecV1 {

    public static final int VERSION = 1;

    private final ObjectMapper mapper;

    public PolicySpecV1(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public CidPolicy parse(String json) {
        if (json == null || json.isBlank()) {
            throw new PolicyValidationException("policy is empty");
        }
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (RuntimeException e) {
            throw new PolicyValidationException("invalid JSON: " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new PolicyValidationException("policy must be a JSON object");
        }
        JsonNode vNode = root.get("v");
        if (vNode == null || !vNode.isIntegralNumber() || vNode.asInt() != VERSION) {
            throw new PolicyValidationException("unsupported or missing policy version 'v'");
        }
        JsonNode r = root.get("retention");
        if (r == null || !r.isObject()) {
            throw new PolicyValidationException("missing 'retention' object");
        }
        Window window = Window.parse(requireText(r, "window"));
        long minAgeMicros = requirePositiveLong(r, "min_age");
        long topRaw = requirePositiveLong(r, "top");
        if (topRaw > Integer.MAX_VALUE) {
            throw new PolicyValidationException("'top' is too large");
        }
        RetentionPolicy.Rank rank = parseRank(requireText(r, "rank"));
        boolean expireCheckpoint = requireBoolean(r, "expire_checkpoint");
        boolean rescanReclaimed = requireBoolean(r, "rescan_reclaimed");
        return new CidPolicy(VERSION, new RetentionPolicy(window, minAgeMicros, (int) topRaw, rank,
                expireCheckpoint, rescanReclaimed));
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode n = node.get(field);
        /**
         * @deprecated Use {@link #isString} instead.
         */
        if (n == null || !n.isString()) {
            throw new PolicyValidationException("missing or non-string '" + field + "'");
        }
        /**
         * Deprecate alias of {@link #asString()}
         * @deprecated Use {@link #asString()} instead.
         */
        return n.asString();
    }

    private static long requirePositiveLong(JsonNode node, String field) {
        JsonNode n = node.get(field);
        if (n == null || !n.isIntegralNumber()) {
            throw new PolicyValidationException("missing or non-integer '" + field + "'");
        }
        long value = n.asLong();
        if (value <= 0) {
            throw new PolicyValidationException("'" + field + "' must be positive");
        }
        return value;
    }

    private static boolean requireBoolean(JsonNode node, String field) {
        JsonNode n = node.get(field);
        if (n == null || !n.isBoolean()) {
            throw new PolicyValidationException("missing or non-boolean '" + field + "'");
        }
        return n.asBoolean();
    }

    private static RetentionPolicy.Rank parseRank(String text) {
        return switch (text) {
            case "age" -> RetentionPolicy.Rank.AGE;
            case "recency" -> RetentionPolicy.Rank.RECENCY;
            default -> throw new PolicyValidationException("invalid rank: " + text);
        };
    }
}
