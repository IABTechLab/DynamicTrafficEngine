// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.factory;

import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.BidRequestEvaluator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.BidRequestEvaluatorOnRuleBasedModel;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.BloomFilterModelEvaluator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.ConfigurableAggregator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.DelegatingModelEvaluator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.ModelEvaluationResultsAggregator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.ModelEvaluator;
import com.amazon.demanddriventrafficevaluator.evaluation.evaluator.RuleBasedModelEvaluator;
import com.amazon.demanddriventrafficevaluator.evaluation.experiment.ExperimentManager;
import com.amazon.demanddriventrafficevaluator.modelfeature.Extraction;
import com.amazon.demanddriventrafficevaluator.modelfeature.Transformation;
import com.amazon.demanddriventrafficevaluator.modelfeature.extractor.Extractor;
import com.amazon.demanddriventrafficevaluator.modelfeature.extractor.ExtractorRegistry;
import com.amazon.demanddriventrafficevaluator.modelfeature.transformer.Transformer;
import com.amazon.demanddriventrafficevaluator.modelfeature.transformer.TransformerRegistry;
import com.amazon.demanddriventrafficevaluator.repository.dao.BloomFilterDao;
import com.amazon.demanddriventrafficevaluator.repository.dao.Dao;
import com.amazon.demanddriventrafficevaluator.repository.dao.LocalCacheDao;
import com.amazon.demanddriventrafficevaluator.repository.dao.S3ObjectDao;
import com.amazon.demanddriventrafficevaluator.repository.dao.S3ObjectListener;
import com.amazon.demanddriventrafficevaluator.repository.entity.ModelConfiguration;
import com.amazon.demanddriventrafficevaluator.repository.entity.ModelFormat;
import com.amazon.demanddriventrafficevaluator.repository.loader.DefaultLoader;
import com.amazon.demanddriventrafficevaluator.repository.loader.model.BloomFilterModelLoader;
import com.amazon.demanddriventrafficevaluator.repository.loader.model.ModelResultLoaderInput;
import com.amazon.demanddriventrafficevaluator.repository.localcache.LocalCacheRegistry;
import com.amazon.demanddriventrafficevaluator.repository.provider.configuration.ConfigurationProvider;
import com.amazon.demanddriventrafficevaluator.repository.provider.configuration.ModelConfigurationProvider;
import com.amazon.demanddriventrafficevaluator.repository.provider.model.BloomFilterModelResultProvider;
import com.amazon.demanddriventrafficevaluator.repository.provider.model.ModelResultProvider;
import com.amazon.demanddriventrafficevaluator.repository.provider.model.RuleBasedModelResultProvider;
import com.amazon.demanddriventrafficevaluator.task.InitializerTask;
import com.amazon.demanddriventrafficevaluator.task.InitializerTaskOnPeriodicTask;
import com.amazon.demanddriventrafficevaluator.task.PeriodicTaskWithRandomizedStart;
import com.amazon.demanddriventrafficevaluator.task.TaskConfiguration;
import com.amazon.demanddriventrafficevaluator.task.TaskInitializer;
import com.amazon.demanddriventrafficevaluator.task.dataloading.BloomFilterPeriodicLoadingTask;
import com.amazon.demanddriventrafficevaluator.task.dataloading.ModelResultPeriodicLoadingInitializerTask;
import com.amazon.demanddriventrafficevaluator.util.PropertiesUtil;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.configuration2.Configuration;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.stream.Collectors;

/**
 * A factory for creating BidRequestEvaluator instances that support both rule-based
 * and bloom filter model evaluation.
 * <p>
 * This factory extends {@link BidRequestEvaluatorFactory} and wires:
 * <ul>
 *   <li>A {@link DelegatingModelEvaluator} with both {@link RuleBasedModelEvaluator}
 *       and {@link BloomFilterModelEvaluator}</li>
 *   <li>A {@link ConfigurableAggregator} as the aggregator (with fallback to
 *       {@link com.amazon.demanddriventrafficevaluator.evaluation.evaluator.ModelEvaluationResultsMaxAggregator}
 *       at evaluation time when the aggregation schema is null)</li>
 *   <li>A {@link TaskInitializer} with both rule-based and bloom filter loading tasks</li>
 * </ul>
 * </p>
 */
@Log4j2
public class DefaultBidRequestEvaluatorFactory extends BidRequestEvaluatorFactory {

    private static final long DEFAULT_PERIOD_MS = 300000L;
    private static final int DEFAULT_MAXIMUM_ATTEMPTS = 5;
    private static final long DEFAULT_MIN_DELAY_BEFORE_ATTEMPT_MS = 100L;
    private static final long DEFAULT_MAX_DELAY_BEFORE_ATTEMPT_MS = 30000L;

    final String sspIdentifier;
    final DefaultTaskInitializerFactory defaultTaskInitializerFactory;
    private final BloomFilterDao bloomFilterDao;
    private final String bucket;
    private final ScheduledExecutorService executor;
    private final S3ObjectDao fileDao;
    private final boolean ownsExecutor;
    private volatile boolean closed;
    // The stage two tasks, built by the first getTaskInitializer() call and reused by every later one, so that
    // retrying a failed init() does not schedule a second model loader next to one the failed attempt scheduled.
    // The stage one tasks are shared the same way by defaultTaskInitializerFactory.getStageOneTasks().
    private List<InitializerTask> stageTwoTasks;
    private List<PeriodicTaskWithRandomizedStart> stageTwoPeriodicTasks;
    // Every periodic task of both stages, which close() cancels.
    private List<PeriodicTaskWithRandomizedStart> periodicTasks;
    // The model loading tasks once an init() has completed; null until one has.
    private volatile List<PeriodicTaskWithRandomizedStart> modelLoadingTasks;
    private volatile boolean ready;
    // The names the registry setup tasks register; listed once, on the first isReady() call that needs them.
    private volatile Set<String> extractorNames;
    private volatile Set<String> transformerNames;

    public DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket
    ) {
        this(supplierName, credentialsProvider, region, bucket, DaemonThreads.newScheduledThreadPool(), true);
    }

    public DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledThreadPoolExecutor executor
    ) {
        this(supplierName, credentialsProvider, region, bucket, executor, false);
    }

    /**
     * Creates a factory whose tasks are all scheduled on the given executor, which may be any
     * {@link ScheduledExecutorService}. The tasks do blocking S3 loads on the executor's threads,
     * so it must not be a non-blocking event loop. The executor is owned by the caller and
     * {@link #close()} never shuts it down.
     */
    public DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledExecutorService executor
    ) {
        this(supplierName, credentialsProvider, region, bucket, executor, false);
    }

    /**
     * Same as {@link #DefaultBidRequestEvaluatorFactory(String, AwsCredentialsProvider, String, String,
     * ScheduledExecutorService)}, downloading S3 objects (configurations, model results and bloom filters) up to
     * {@code maxS3ObjectSizeBytes}; a larger one is skipped as not found.
     */
    public DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledExecutorService executor,
            long maxS3ObjectSizeBytes
    ) {
        this(supplierName, credentialsProvider, region, bucket, executor, false, maxS3ObjectSizeBytes,
                S3ObjectListener.NO_OP);
    }

    /**
     * Same as {@link #DefaultBidRequestEvaluatorFactory(String, AwsCredentialsProvider, String, String,
     * ScheduledExecutorService, long)}, telling {@code s3ObjectListener} when an S3 object (configuration, model result
     * or bloom filter) is skipped as too large, is missing, or cannot be read.
     */
    public DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledExecutorService executor,
            long maxS3ObjectSizeBytes,
            S3ObjectListener s3ObjectListener
    ) {
        this(supplierName, credentialsProvider, region, bucket, executor, false, maxS3ObjectSizeBytes,
                s3ObjectListener);
    }

    private DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledExecutorService executor,
            boolean ownsExecutor
    ) {
        this(supplierName, credentialsProvider, region, bucket, executor, ownsExecutor,
                S3ObjectDao.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES, S3ObjectListener.NO_OP);
    }

    private DefaultBidRequestEvaluatorFactory(
            String supplierName,
            AwsCredentialsProvider credentialsProvider,
            String region,
            String bucket,
            ScheduledExecutorService executor,
            boolean ownsExecutor,
            long maxS3ObjectSizeBytes,
            S3ObjectListener s3ObjectListener
    ) {
        // Before the S3 client: the JVM-wide client is built by the first caller, so an invalid call must not build it.
        S3ObjectDao.checkMaxObjectSizeBytes(maxS3ObjectSizeBytes);
        Objects.requireNonNull(s3ObjectListener, "s3ObjectListener");
        this.sspIdentifier = supplierName;
        this.defaultTaskInitializerFactory = new DefaultTaskInitializerFactory(
                supplierName, credentialsProvider, region, bucket, executor, maxS3ObjectSizeBytes, s3ObjectListener);
        this.bloomFilterDao = new BloomFilterDao();
        this.bucket = bucket;
        this.executor = executor;
        this.fileDao = new S3ObjectDao(
                AWSServiceClientFactory.getInstance().getS3Client(credentialsProvider, region), maxS3ObjectSizeBytes,
                s3ObjectListener);
        this.ownsExecutor = ownsExecutor;
    }

    /** The largest S3 object this factory's loads download. */
    long maxS3ObjectSizeBytes() {
        return fileDao.getMaxObjectSizeBytes();
    }

    /** The listener this factory's bloom filter loads report skipped or failed S3 objects to. */
    S3ObjectListener s3ObjectListener() {
        return fileDao.getListener();
    }

    @Override
    public synchronized TaskInitializer getTaskInitializer() {
        log.info("getTaskInitializer Initializing task initializer with bloom filter support");
        Configuration taskProperties = PropertiesUtil.getTaskProperties();
        long overallTimeoutMs = taskProperties.getLong("overall.execution-timeout", 600000L);
        if (overallTimeoutMs <= 0L) {
            throw new IllegalStateException("Invalid overall execution timeout which should be larger than 0.");
        }

        requireOpen();
        List<InitializerTask> stageOneTasks = getStageOneTasks();
        if (stageTwoTasks == null) {
            ModelResultPeriodicLoadingInitializerTask ruleBasedTask =
                    defaultTaskInitializerFactory.getInitializerTaskForPeriodicLoadingRuleBasedModelResult();
            InitializerTaskOnPeriodicTask bloomFilterTask = getInitializerTaskForPeriodicLoadingBloomFilterModelResult();
            stageTwoTasks = List.of(new RunUntilSucceeded(ruleBasedTask), new RunUntilSucceeded(bloomFilterTask));
            stageTwoPeriodicTasks = List.of(ruleBasedTask.getTask(), bloomFilterTask.getTask());
        }
        List<PeriodicTaskWithRandomizedStart> tasks = stageTwoPeriodicTasks;
        if (periodicTasks == null) {
            List<PeriodicTaskWithRandomizedStart> all = new ArrayList<>();
            for (InitializerTask task : stageOneTasks) {
                InitializerTask unwrapped = task instanceof RunUntilSucceeded wrapper ? wrapper.getTask() : task;
                if (unwrapped instanceof InitializerTaskOnPeriodicTask periodic) {
                    all.add(periodic.getTask());
                }
            }
            all.addAll(stageTwoPeriodicTasks);
            periodicTasks = List.copyOf(all);
        }

        // close() cancels every task in periodicTasks, built above, and a cancelled task that an init() in progress
        // schedules afterwards cancels itself, so a closed factory leaves nothing scheduled.
        return new TaskInitializer(stageOneTasks, stageTwoTasks, overallTimeoutMs, () -> modelLoadingTasks = tasks,
                this::requireOpen);
    }

    /**
     * {@inheritDoc}
     * <p>
     * This factory waits for its rule-based model-result and bloom-filter loading tasks. Every
     * {@link TaskInitializer} it returns shares them and schedules each one only once, so after a
     * failed {@code init()} a successful retry makes this method turn true without a second set of
     * loaders.
     * </p>
     * <p>
     * False once {@link #close()} has been called.
     * </p>
     */
    @Override
    public boolean isReady() {
        if (closed) {
            // a closed factory loads nothing more, whatever a run in progress at close() completed
            return false;
        }
        if (ready) {
            return true;
        }
        List<PeriodicTaskWithRandomizedStart> tasks = modelLoadingTasks;
        if (tasks == null || !tasks.stream().allMatch(PeriodicTaskWithRandomizedStart::hasFinishedFirstRun)) {
            return false;
        }
        try {
            if (extractorNames == null || transformerNames == null) {
                extractorNames = getProviderNames(Extractor.class);
                transformerNames = getProviderNames(Transformer.class);
            }
        } catch (ServiceConfigurationError e) {
            log.error("isReady: cannot list the feature extractor and transformer providers", e);
            return false;
        }
        if (ExtractorRegistryFactory.getInstance().getSingleton().getRecords().keySet().containsAll(extractorNames)
                && TransformerRegistryFactory.getInstance().getSingleton().getRecords().keySet()
                .containsAll(transformerNames)) {
            ready = true;
        }
        return ready;
    }

    // The names the registry setup tasks register: the simple class names of the ServiceLoader providers.
    private static Set<String> getProviderNames(Class<?> type) {
        return ServiceLoader.load(type).stream()
                .map(provider -> provider.type().getSimpleName())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public BidRequestEvaluator getEvaluator() {
        ExperimentManager experimentManager = ExperimentManagerFactory.getInstance().provideExperimentManager();
        ConfigurationProvider<ModelConfiguration> modelConfigurationProvider = provideModelConfigurationProvider();
        ModelEvaluator modelEvaluator = provideModelEvaluator();
        ModelEvaluationResultsAggregator modelEvaluationResultsAggregator = provideModelEvaluationResultsAggregator();
        return new BidRequestEvaluatorOnRuleBasedModel(
                sspIdentifier,
                experimentManager,
                modelConfigurationProvider,
                modelEvaluator,
                modelEvaluationResultsAggregator
        );
    }

    /**
     * Cancels the periodic refreshes and model loads this factory scheduled, on whichever executor,
     * and shuts down the scheduled executor this factory created itself, letting a running load and
     * already queued one-shot tasks finish. An executor passed to the constructor is left running. Safe to call more than once. A closed factory cannot
     * be initialized again: {@link #getTaskInitializer()} and {@code init()} on an initializer
     * obtained earlier throw {@link IllegalStateException}; create a new factory instead.
     */
    @Override
    public void close() {
        closed = true;
        cancelPeriodicTasks();
        if (ownsExecutor) {
            executor.shutdown();
        }
    }

    private synchronized void cancelPeriodicTasks() {
        if (periodicTasks != null) {
            periodicTasks.forEach(PeriodicTaskWithRandomizedStart::cancel);
        }
    }

    // The tasks are built once and a retry runs only those that have not succeeded, so without this check an
    // init() after close() would return normally while nothing is scheduled any more.
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("This factory is closed; create a new one");
        }
    }

    ModelConfigurationProvider provideModelConfigurationProvider() {
        LocalCacheRegistry localCacheRegistry = DefaultLocalCacheRegistryFactory.getInstance().getDefaultLocalCacheRegistrySingleton();
        return new ModelConfigurationProvider(new LocalCacheDao<>(localCacheRegistry));
    }

    ModelEvaluator provideModelEvaluator() {
        ExtractorRegistry extractorRegistry = ExtractorRegistryFactory.getInstance().getSingleton();
        Extraction extraction = new Extraction(extractorRegistry);
        TransformerRegistry transformerRegistry = TransformerRegistryFactory.getInstance().getSingleton();
        Transformation transformation = new Transformation(transformerRegistry);

        // Rule-based evaluator
        LocalCacheRegistry localCacheRegistry = DefaultLocalCacheRegistryFactory.getInstance().getDefaultLocalCacheRegistrySingleton();
        Dao<String, Double> ruleBasedModelResultDao = new LocalCacheDao<>(localCacheRegistry);
        ModelResultProvider ruleBasedModelResultProvider = new RuleBasedModelResultProvider(ruleBasedModelResultDao);
        RuleBasedModelEvaluator ruleBasedModelEvaluator = new RuleBasedModelEvaluator(extraction, transformation, ruleBasedModelResultProvider);

        // Bloom filter evaluator
        ModelResultProvider bloomFilterModelResultProvider = new BloomFilterModelResultProvider(bloomFilterDao);
        BloomFilterModelEvaluator bloomFilterModelEvaluator = new BloomFilterModelEvaluator(extraction, transformation, bloomFilterModelResultProvider);

        // Delegating evaluator that routes based on ModelFormat
        Map<ModelFormat, ModelEvaluator> evaluatorsByFormat = Map.of(
                ModelFormat.RULE_BASED, ruleBasedModelEvaluator,
                ModelFormat.BLOOM_FILTER, bloomFilterModelEvaluator
        );
        return new DelegatingModelEvaluator(evaluatorsByFormat);
    }

    ModelEvaluationResultsAggregator provideModelEvaluationResultsAggregator() {
        return new ConfigurableAggregator();
    }

    private List<InitializerTask> getStageOneTasks() {
        return defaultTaskInitializerFactory.getStageOneTasks();
    }

    private InitializerTaskOnPeriodicTask getInitializerTaskForPeriodicLoadingBloomFilterModelResult() {
        LocalCacheRegistry localCacheRegistry = DefaultLocalCacheRegistryFactory.getInstance().getDefaultLocalCacheRegistrySingleton();
        LocalCacheDao<String, ModelConfiguration> modelConfigurationCacheDao = new LocalCacheDao<>(localCacheRegistry);
        ConfigurationProvider<ModelConfiguration> modelConfigurationProvider = new ModelConfigurationProvider(modelConfigurationCacheDao);
        Dao<String, String> fileIdentifierCacheDao = new LocalCacheDao<>(localCacheRegistry);
        DefaultLoader<ModelResultLoaderInput> bloomFilterModelLoader = new BloomFilterModelLoader(
                fileIdentifierCacheDao, bloomFilterDao, fileDao
        );
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("model-result.bloom-filter");
        BloomFilterPeriodicLoadingTask task = new BloomFilterPeriodicLoadingTask(
                sspIdentifier,
                "BloomFilterModelResultPeriodicLoading",
                taskConfiguration.getPeriodMs(),
                executor,
                modelConfigurationProvider,
                bloomFilterModelLoader,
                bucket
        );
        return new InitializerTaskOnPeriodicTask(
                "BloomFilterModelResultPeriodicLoadingInitializer",
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs(),
                task
        );
    }

    private TaskConfiguration getTaskConfigurationFromProperties(String taskType) {
        Configuration taskProperties = PropertiesUtil.getTaskProperties();
        long periodMs = taskProperties.getLong("period.ms." + taskType,
                taskProperties.getLong("period.ms", DEFAULT_PERIOD_MS));
        int maximumAttempts = taskProperties.getInt("maximum.attempts." + taskType,
                taskProperties.getInt("maximum.attempts", DEFAULT_MAXIMUM_ATTEMPTS));
        long minDelayBeforeAttemptMs = taskProperties.getLong("min.delay.before.attempt.ms." + taskType,
                taskProperties.getLong("min.delay.before.attempt.ms", DEFAULT_MIN_DELAY_BEFORE_ATTEMPT_MS));
        long maxDelayBeforeAttemptMs = taskProperties.getLong("max.delay.before.attempt.ms." + taskType,
                taskProperties.getLong("max.delay.before.attempt.ms", DEFAULT_MAX_DELAY_BEFORE_ATTEMPT_MS));
        return TaskConfiguration.builder()
                .maximumAttempts(maximumAttempts)
                .minDelayBeforeAttemptMs(minDelayBeforeAttemptMs)
                .maxDelayBeforeAttemptMs(maxDelayBeforeAttemptMs)
                .periodMs(periodMs)
                .build();
    }
}
