package cn.tianlong.tlobject.aiagent;

import java.util.Map;

/**
 * 内置结果处理函数 submit_result 的每轮控制器（由 TLAiAgent 按 Agent 配置构造）。
 *
 * <p>submit_result 是 TLAiAgent 内部函数：模型调用它时由 TLAiAgent/ChatTurn 自己拦截、
 * 校验并产出标准信封；工具执行器不参与、不加工。{@link #required} 模式下模型必须调用
 * 它提交结果（未调用走门禁重试/判失败）。每个 Agent 可个性化：schema/描述由 TLAiAgent
 * 构造参数时定制，处理器由 TLAiAgent 校验回调实现（默认校验 + 自定义 schema + handler 模块
 * + 子类钩子）。</p>
 */
final class SubmitResultController implements TLAiAgentParamString {

    static final String FUNCTION_NAME = AGENT_SUBMITRESULT;

    interface Validator {
        Validation validate(Map<String, Object> args);
    }

    static final class Validation {
        final boolean ok;
        final String error;
        final Map<String, Object> payload;

        private Validation(boolean ok, String error, Map<String, Object> payload) {
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.payload = payload;
        }

        static Validation ok(Map<String, Object> payload) {
            return new Validation(true, "", payload);
        }

        static Validation fail(String error) {
            return new Validation(false, error, null);
        }
    }

    final boolean enabled;
    final boolean required;
    final int maxRetries;
    final String description;
    final Map<String, Object> parameters;
    final Validator validator;

    SubmitResultController(boolean enabled, boolean required, int maxRetries,
                           String description, Map<String, Object> parameters,
                           Validator validator) {
        this.enabled = enabled;
        this.required = required;
        this.maxRetries = Math.max(0, maxRetries);
        this.description = description == null ? "" : description;
        this.parameters = parameters;
        this.validator = validator;
    }

    Validation validate(Map<String, Object> args) {
        if (validator == null) return Validation.ok(args);
        return validator.validate(args);
    }
}
