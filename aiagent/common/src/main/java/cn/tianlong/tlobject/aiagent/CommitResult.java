package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.Collections;
import java.util.List;

/** commit 的结果：给调用方的返回消息 + 护栏后的最终文本（用于发终帧）+ 结构化文件报告。 */
final class CommitResult {
    final TLMsg returnMsg;
    final String finalText;
    final List<String> files;
    final List<String> deletedFiles;

    CommitResult(TLMsg returnMsg, String finalText) {
        this(returnMsg, finalText, Collections.emptyList(), Collections.emptyList());
    }

    CommitResult(TLMsg returnMsg, String finalText, List<String> files, List<String> deletedFiles) {
        this.returnMsg = returnMsg;
        this.finalText = finalText;
        this.files = files == null ? Collections.emptyList() : files;
        this.deletedFiles = deletedFiles == null ? Collections.emptyList() : deletedFiles;
    }
}
