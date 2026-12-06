package top.bcw2.slotsync.common;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonValue;

/// 列表类响应体基类（四流共享，改动需四流会签）。
///
/// GT：protocol-v1.md §1、control-plane-v1.md §6：响应形如
/// `{"<items>": [...], "total": <int>}`。本类统一列表类响应体，
/// 两个可变点下放到子类：
///
/// - items 键名由子类构造参数 `itemsKey` 固定；
/// - 条目元素类型由子类继承时的类型参数 `T` 固定，编译期可校验。
///
/// 新增列表端点只需新增子类，本类不动。
///
/// `total` 恒为当前总条目数（不受分页影响）。缺省 `start:end` 时items为空列表。
///
/// **为什么构造注入而非模板方法**：数据由子类构造时经 `super(...)` 传入，漏传编译不过、
/// 传 null 在构造期即抛，不存在「子类字段忘赋值、序列化期才炸」的失败路径。同理不做懒获取
/// ——取值推迟到序列化时刻会把异常搬进 `HttpMessageConverter`（此时响应可能已 committed，
/// 统一错误体约定失效），而本形态下延迟几微秒取一次并无收益，且破坏响应体的“构造时快照”语义。
///
/// 出口专用：只有 [JsonValue] 序列化出口，不提供反序列化构造。Java 侧读值走 [itemsKey()]
/// 等访问器。键序不作承诺（`Map.of` 迭代顺序未定义），断言须比较 Map/JSON 树而非字符串。
public abstract class PageResponse<T> {

    private final String itemsKey;
    private final List<T> items;
    private final long total;

    /// GT 规定的 items 键名、分页条目与总数在此固定；items 元素类型由继承时的 `T` 决定。
    ///
    /// @param itemsKey GT 规定的 items 键名，由子类固定传入
    /// @param items    已按分页截取的条目；非 null，元素非 null（构造时拷贝为不可变列表）
    /// @param total    当前总条目数（不受分页影响）
    protected PageResponse(String itemsKey, List<T> items, long total) {
        this.itemsKey = Objects.requireNonNull(itemsKey, "itemsKey");
        this.items = List.copyOf(Objects.requireNonNull(items, "items")); // 构造时快照数据
        this.total = total;
    }

    /// items 键名（slots/tokens/sessions/clients/versions）。
    public final String itemsKey() {
        return itemsKey;
    }

    /// 已按分页截取的条目（构造时拷贝，不可变）。
    public final List<T> items() {
        return items;
    }

    /// 当前总条目数。
    public final long total() {
        return total;
    }

    /// 唯一序列化出口：`{"<items>": [...], "total": N}`。
    @JsonValue
    final Map<String, Object> envelope() {
        return Map.of(itemsKey, items, "total", total);
    }
}