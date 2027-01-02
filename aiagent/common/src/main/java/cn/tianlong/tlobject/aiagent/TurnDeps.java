package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLObjectFactory;

/** ChatTurn 的外部依赖（生产由 TLAiAgent.TurnRoles 提供，测试用替身）。 */
final class TurnDeps {

    final TLObjectFactory factory;
    /** 工具进度透传目标（父 Agent） */
    final IObject parentAgent;
    final IObject llmProvider;
    final IObject toolManager;
    final IObject toolExecutor;
    final TurnViewBuilder viewBuilder;
    final TurnCommitter committer;
    final TurnObserver observer;
    final AttachmentPipeline attachments;
    final ToolResultAppender appender;
    final StreamHandleRegistry streams;
    /** 轮内插话队列（null=不支持，旧测试兼容） */
    final TurnSteering steering;
    /** 内置结果处理函数 submit_result 的控制器（null=不启用，旧测试兼容） */
    final SubmitResultController submitResult;
    /** 异步工具事件队列（null=不支持，旧测试兼容）：轮内 pending async 的进展/终态事件由此进入 */
    final TurnAsyncEvents asyncEvents;

    TurnDeps(TLObjectFactory factory, IObject parentAgent,
             IObject llmProvider, IObject toolManager, IObject toolExecutor,
             TurnViewBuilder viewBuilder, TurnCommitter committer, TurnObserver observer,
             AttachmentPipeline attachments, ToolResultAppender appender,
             StreamHandleRegistry streams) {
        this(factory, parentAgent, llmProvider, toolManager, toolExecutor,
                viewBuilder, committer, observer, attachments, appender, streams, null, null, null);
    }

    TurnDeps(TLObjectFactory factory, IObject parentAgent,
             IObject llmProvider, IObject toolManager, IObject toolExecutor,
             TurnViewBuilder viewBuilder, TurnCommitter committer, TurnObserver observer,
             AttachmentPipeline attachments, ToolResultAppender appender,
             StreamHandleRegistry streams, TurnSteering steering) {
        this(factory, parentAgent, llmProvider, toolManager, toolExecutor,
                viewBuilder, committer, observer, attachments, appender, streams, steering, null, null);
    }

    TurnDeps(TLObjectFactory factory, IObject parentAgent,
             IObject llmProvider, IObject toolManager, IObject toolExecutor,
             TurnViewBuilder viewBuilder, TurnCommitter committer, TurnObserver observer,
             AttachmentPipeline attachments, ToolResultAppender appender,
             StreamHandleRegistry streams, TurnSteering steering,
             SubmitResultController submitResult) {
        this(factory, parentAgent, llmProvider, toolManager, toolExecutor,
                viewBuilder, committer, observer, attachments, appender, streams, steering,
                submitResult, null);
    }

    TurnDeps(TLObjectFactory factory, IObject parentAgent,
             IObject llmProvider, IObject toolManager, IObject toolExecutor,
             TurnViewBuilder viewBuilder, TurnCommitter committer, TurnObserver observer,
             AttachmentPipeline attachments, ToolResultAppender appender,
             StreamHandleRegistry streams, TurnSteering steering,
             SubmitResultController submitResult, TurnAsyncEvents asyncEvents) {
        this.factory = factory;
        this.parentAgent = parentAgent;
        this.llmProvider = llmProvider;
        this.toolManager = toolManager;
        this.toolExecutor = toolExecutor;
        this.viewBuilder = viewBuilder;
        this.committer = committer;
        this.observer = observer;
        this.attachments = attachments;
        this.appender = appender;
        this.streams = streams;
        this.steering = steering;
        this.submitResult = submitResult;
        this.asyncEvents = asyncEvents;
    }
}
