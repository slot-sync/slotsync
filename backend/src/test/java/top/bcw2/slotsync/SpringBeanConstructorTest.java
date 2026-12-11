package top.bcw2.slotsync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Constructor;
import java.util.Arrays;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import top.bcw2.slotsync.oauth.TokenUsageRecorder;

/// 守住一类只在「真正启动应用」时才暴露的故障。
///
/// Spring 的构造器选择规则是死的：
/// - 只有一个构造器 → 直接用它；
/// - 有多个构造器 → 用被 `@Autowired` 标注的那个；
/// - 多个构造器且都没标 `@Autowired` → 退回无参构造器，没有无参构造器就抛
///   `No default constructor found`，整个应用上下文起不来。
///
/// 单元测试都是自己 `new` 出来的，所以这种问题在测试阶段完全看不见，
/// 只有真正 `java -jar` 启动时才会炸（CI 的 smoke 步骤就是这么发现的）。
class SpringBeanConstructorTest {

    /// 回归用例：`TokenUsageRecorder` 有两个构造器，之前没标 `@Autowired`，
    /// 容器启动时直接失败。
    @Test
    void theRecorderCanBeConstructedByTheContainer() {
        JdbcTemplate cpTemplate = new JdbcTemplate(mock(DataSource.class));
        new ApplicationContextRunner()
                .withBean("cpJdbcTemplate", JdbcTemplate.class, () -> cpTemplate)
                .withBean(TokenUsageRecorder.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(TokenUsageRecorder.class);
                });
    }

    /// 全量体检：所有 Spring Bean 都要满足「容器能挑出构造器」的条件。
    @Test
    void everySpringBeanHasAContainerResolvableConstructor() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));

        scanner.findCandidateComponents("top.bcw2.slotsync").forEach(definition -> {
            Class<?> type = resolve(definition.getBeanClassName());
            Constructor<?>[] constructors = type.getDeclaredConstructors();
            long autowired = Arrays.stream(constructors)
                    .filter(candidate -> candidate.isAnnotationPresent(Autowired.class))
                    .count();
            boolean hasDefault = Arrays.stream(constructors)
                    .anyMatch(candidate -> candidate.getParameterCount() == 0);

            boolean resolvable = constructors.length == 1 || autowired == 1 || hasDefault;
            assertThat(resolvable)
                    .as("%s 有 %d 个构造器，其中 %d 个标了 @Autowired，"
                            + "且没有无参构造器——Spring 无法挑选，启动会报 No default constructor found",
                            type.getName(), constructors.length, autowired)
                    .isTrue();
        });
    }

    private Class<?> resolve(String className) {
        try {
            return ClassUtils.forName(className, getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalStateException("无法加载 " + className, e);
        }
    }
}
