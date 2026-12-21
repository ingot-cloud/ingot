package com.ingot.cloud.iam.domain.download;

import com.ingot.framework.file.Artifact;

/**
 * <p>根据来源任务的已提交状态裁决文件登记结果。</p>
 * @author jy
 * @since 1.0.0
 */
public interface ArtifactResolver {
    Artifact.Resolution resolve(Artifact.Probe probe);
}
