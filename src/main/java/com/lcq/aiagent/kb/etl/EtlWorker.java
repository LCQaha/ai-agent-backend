package com.lcq.aiagent.kb.etl;

import com.lcq.aiagent.kb.storage.UploadStorage;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
public class EtlWorker {
    private static final Logger log = LoggerFactory.getLogger(EtlWorker.class);
    private final EtlService jobs;
    private final UploadStorage storage;
    private final KnowledgeFileReader reader;
    private final EmbeddingModel embeddings;
    private final int batchSize;
    private final Duration pollInterval;
    // I/O and model calls can take minutes. Leave Spring's scheduler free for upload and session cleanup.
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            task -> {
                Thread thread = new Thread(task, "kb-etl-worker");
                thread.setDaemon(true);
                return thread;
            });

    public EtlWorker(EtlService jobs, UploadStorage storage, KnowledgeFileReader reader, EmbeddingModel embeddings,
                     @Value("${app.kb.etl.batch-size:16}") int batchSize,
                     @Value("${app.kb.etl.poll-interval:2s}") Duration pollInterval) {
        if (batchSize < 1 || batchSize > 64 || pollInterval.toMillis() < 1) {
            throw new IllegalArgumentException("索引批量大小应为 1～64，轮询间隔须大于零");
        }
        this.jobs = jobs;
        this.storage = storage;
        this.reader = reader;
        this.embeddings = embeddings;
        this.batchSize = batchSize;
        this.pollInterval = pollInterval;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        executor.scheduleWithFixedDelay(() -> {
            try {
                processOne();
            } catch (RuntimeException failure) {
                log.warn("知识库索引队列暂时不可用（{}）", failure.getClass().getSimpleName());
            }
        }, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() {
        executor.shutdownNow();
    }

    void processOne() {
        var job = jobs.claim();
        if (job == null) return;
        var batch = new Batch(job);
        try (var source = storage.openVersion(job.bucket(), job.key(), job.version())) {
            batch.phase = "读取或解析原件失败，请检查文件内容和编码";
            reader.read(job.path(), source, batch::accept);
            batch.flush();
            if (batch.count == 0) jobs.fail(job, "原件没有可索引的正文");
            else jobs.finish(job);
        } catch (Superseded ignored) {
            // The document was deleted/replaced, or another worker owns this lease.
        } catch (KnowledgeFileReader.FileFormatException malformed) {
            jobs.fail(job, malformed.getMessage());
            log.warn("索引任务 {} 原件格式错误：{}", job.taskId(), malformed.getMessage());
        } catch (IOException | RuntimeException failure) {
            jobs.fail(job, batch.phase);
            log.warn("索引任务 {} 失败：{}（{}）", job.taskId(), batch.phase, failure.getClass().getSimpleName());
        }
    }

    private static final class Superseded extends RuntimeException {}

    private class Batch {
        final EtlService.Work job;
        final List<KnowledgeFileReader.Chunk> chunks = new ArrayList<>(batchSize);
        int count;
        int dimensions;
        String phase = "无法打开指定版本的 RustFS 原件";

        Batch(EtlService.Work job) {
            this.job = job;
        }

        void accept(KnowledgeFileReader.Chunk chunk) {
            chunks.add(chunk);
            if (chunks.size() == batchSize) flush();
        }

        void flush() {
            if (chunks.isEmpty()) return;
            phase = "数据库无法保存索引批次，请检查 pgvector";
            if (!jobs.renew(job)) throw new Superseded();
            phase = "向量模型调用失败或返回了无效向量，请检查模型配置后重试";
            var texts = chunks.stream().map(c -> bounded(job.path()) + "\n" + bounded(c.section()) + "\n" + c.text()).toList();
            List<float[]> vectors = embeddings.embed(texts);
            if (vectors.size() != chunks.size()) throw new IllegalStateException("向量数量不符");
            for (float[] vector : vectors) {
                if (dimensions == 0) dimensions = vector.length;
                if (vector.length == 0 || vector.length != dimensions) throw new IllegalStateException("向量维度不符");
                boolean nonzero = false;
                for (float coordinate : vector) {
                    if (!Float.isFinite(coordinate)) throw new IllegalStateException("向量含非有限数值");
                    nonzero |= coordinate != 0;
                }
                if (!nonzero) throw new IllegalStateException("零向量无法用于余弦检索");
            }
            phase = "数据库无法保存索引批次，请检查 pgvector";
            if (!jobs.append(job, count, chunks, vectors)) throw new Superseded();
            count += chunks.size();
            chunks.clear();
            phase = "读取或解析原件失败，请检查文件内容和编码";
        }

        private static String bounded(String text) {
            return text.substring(0, text.offsetByCodePoints(0, Math.min(text.codePointCount(0, text.length()), 256)));
        }
    }
}
