// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.demanddriventrafficevaluator.factory;

import com.amazon.demanddriventrafficevaluator.modelfeature.ModelFeatureOperator;
import com.amazon.demanddriventrafficevaluator.modelfeature.Registry;
import com.amazon.demanddriventrafficevaluator.modelfeature.extractor.Extractor;
import com.amazon.demanddriventrafficevaluator.modelfeature.transformer.Transformer;
import com.amazon.demanddriventrafficevaluator.repository.dao.Dao;
import com.amazon.demanddriventrafficevaluator.repository.dao.LocalCacheDao;
import com.amazon.demanddriventrafficevaluator.repository.dao.S3ObjectDao;
import com.amazon.demanddriventrafficevaluator.repository.dao.S3ObjectListener;
import com.amazon.demanddriventrafficevaluator.repository.entity.ExperimentConfiguration;
import com.amazon.demanddriventrafficevaluator.repository.entity.ModelConfiguration;
import com.amazon.demanddriventrafficevaluator.repository.loader.DefaultLoader;
import com.amazon.demanddriventrafficevaluator.repository.loader.configuration.ConfigurationLoaderInput;
import com.amazon.demanddriventrafficevaluator.repository.loader.configuration.DefaultConfigurationLoader;
import com.amazon.demanddriventrafficevaluator.repository.loader.configuration.ExperimentConfigurationLoader;
import com.amazon.demanddriventrafficevaluator.repository.loader.model.ModelResultLoaderInput;
import com.amazon.demanddriventrafficevaluator.repository.loader.model.RuleBasedModelResultLoader;
import com.amazon.demanddriventrafficevaluator.repository.localcache.LocalCacheRegistry;
import com.amazon.demanddriventrafficevaluator.repository.provider.configuration.ConfigurationProvider;
import com.amazon.demanddriventrafficevaluator.repository.provider.configuration.ModelConfigurationProvider;
import com.amazon.demanddriventrafficevaluator.task.InitializerTask;
import com.amazon.demanddriventrafficevaluator.task.InitializerTaskOnOneShotTask;
import com.amazon.demanddriventrafficevaluator.task.InitializerTaskOnPeriodicTask;
import com.amazon.demanddriventrafficevaluator.task.TaskConfiguration;
import com.amazon.demanddriventrafficevaluator.task.TaskInitializer;
import com.amazon.demanddriventrafficevaluator.task.dataloading.ConfigurationPeriodicLoadingTask;
import com.amazon.demanddriventrafficevaluator.task.dataloading.ModelResultPeriodicLoadingInitializerTask;
import com.amazon.demanddriventrafficevaluator.task.dataloading.ModelResultPeriodicLoadingTask;
import com.amazon.demanddriventrafficevaluator.task.registrysetup.ModelFeatureOperatorRegistrySetupTask;
import com.amazon.demanddriventrafficevaluator.util.PropertiesUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.configuration2.Configuration;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static com.amazon.demanddriventrafficevaluator.repository.dao.LocalCacheDao.CACHE_KEY_EXPERIMENT_CONFIGURATION;
import static com.amazon.demanddriventrafficevaluator.repository.dao.LocalCacheDao.CACHE_KEY_MODEL_CONFIGURATION;

/**
 * A factory class for creating and configuring task initializers and related components.
 * <p>
 * This class is responsible for setting up various initialization tasks, including
 * configuration loading, model result loading, and feature extractor/transformer registration.
 * It provides methods to create and configure these tasks with appropriate settings and dependencies.
 * </p>
 */
@Log4j2
public class DefaultTaskInitializerFactory {

    private static final long DEFAULT_OVERALL_EXECUTION_TIMEOUT = 600000L;
    private static final long DEFAULT_PERIOD_MS = 300000L;
    private static final int DEFAULT_MAXIMUM_ATTEMPTS = 5;
    private static final long DEFAULT_MIN_DELAY_BEFORE_ATTEMPT_MS = 100L;
    private static final long DEFAULT_MAX_DELAY_BEFORE_ATTEMPT_MS = 30000L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final LocalCacheRegistry localCacheRegistry = DefaultLocalCacheRegistryFactory.getInstance().getDefaultLocalCacheRegistrySingleton();

    private final String sspIdentifier;
    private final S3Client s3Client;
    private final S3ObjectDao fileDao;
    private final String bucket;

    private final ScheduledExecutorService executor;

    // Built by the first call that needs them and reused by every later one, each task wrapped in a
    // RunUntilSucceeded, so that retrying a failed init() runs only the tasks that did not succeed and does not
    // schedule a second periodic refresh next to one the failed attempt scheduled.
    private List<InitializerTask> stageOneTasks;
    private List<InitializerTask> stageTwoTasks;

    public DefaultTaskInitializerFactory(String sspIdentifier, AwsCredentialsProvider credentialsProvider, String region, String bucket) {
        this(sspIdentifier, credentialsProvider, region, bucket, DaemonThreads.newScheduledThreadPool());
    }

    public DefaultTaskInitializerFactory(String sspIdentifier, AwsCredentialsProvider credentialsProvider, String region, String bucket, ScheduledThreadPoolExecutor executor) {
        this(sspIdentifier, credentialsProvider, region, bucket, (ScheduledExecutorService) executor);
    }

    public DefaultTaskInitializerFactory(String sspIdentifier, AwsCredentialsProvider credentialsProvider, String region, String bucket, ScheduledExecutorService executor) {
        this(sspIdentifier, credentialsProvider, region, bucket, executor, S3ObjectDao.DEFAULT_MAX_S3_OBJECT_SIZE_BYTES);
    }

    /**
     * Same as {@link #DefaultTaskInitializerFactory(String, AwsCredentialsProvider, String, String, ScheduledExecutorService)},
     * downloading S3 objects up to {@code maxS3ObjectSizeBytes}; a larger one is skipped as not found.
     */
    public DefaultTaskInitializerFactory(String sspIdentifier, AwsCredentialsProvider credentialsProvider, String region, String bucket, ScheduledExecutorService executor, long maxS3ObjectSizeBytes) {
        this(sspIdentifier, credentialsProvider, region, bucket, executor, maxS3ObjectSizeBytes, S3ObjectListener.NO_OP);
    }

    /**
     * Same as {@link #DefaultTaskInitializerFactory(String, AwsCredentialsProvider, String, String, ScheduledExecutorService, long)},
     * telling {@code s3ObjectListener} when a configuration or model result file is skipped as too large, is missing,
     * or cannot be read.
     */
    public DefaultTaskInitializerFactory(String sspIdentifier, AwsCredentialsProvider credentialsProvider, String region, String bucket, ScheduledExecutorService executor, long maxS3ObjectSizeBytes, S3ObjectListener s3ObjectListener) {
        // Before the S3 client: the JVM-wide client is built by the first caller, so an invalid call must not build it.
        S3ObjectDao.checkMaxObjectSizeBytes(maxS3ObjectSizeBytes);
        Objects.requireNonNull(s3ObjectListener, "s3ObjectListener");
        this.sspIdentifier = sspIdentifier;
        this.s3Client = AWSServiceClientFactory.getInstance().getS3Client(credentialsProvider, region);
        this.fileDao = new S3ObjectDao(s3Client, maxS3ObjectSizeBytes, s3ObjectListener);
        this.bucket = bucket;
        this.executor = executor;
    }

    /** The largest S3 object this factory's loads download. */
    long maxS3ObjectSizeBytes() {
        return fileDao.getMaxObjectSizeBytes();
    }

    /** The listener this factory's loads report skipped or failed S3 objects to. */
    S3ObjectListener s3ObjectListener() {
        return fileDao.getListener();
    }

    /**
     * Returns a {@link TaskInitializer} for the configuration, rule-based model result and registry setup tasks.
     * <p>
     * Every initializer this factory returns shares the same tasks, and each task runs until it has succeeded
     * once: a retry after a failed {@code init()} runs only the tasks that did not succeed, and a later
     * {@code init()} after a successful one schedules no second set of periodic tasks.
     * </p>
     *
     * @return the task initializer.
     */
    public synchronized TaskInitializer getTaskInitializer() {
        log.warn("getTaskInitializer Initializing task initializer");
        Configuration taskProperties = PropertiesUtil.getTaskProperties();
        long overallTimeoutMs = taskProperties.getLong("overall.execution-timeout", DEFAULT_OVERALL_EXECUTION_TIMEOUT);
        if (overallTimeoutMs <= 0L) {
            throw new IllegalStateException("Invalid overall execution timeout which should be larger than 0.");
        }
        return new TaskInitializer(getStageOneTasks(), getStageTwoTasks(), overallTimeoutMs);
    }

    /**
     * Package-private: consumed by {@link DefaultBidRequestEvaluatorFactory}
     * to reuse shared initialization tasks. Do not change signature without
     * updating that class.
     * <p>
     * The tasks are built on the first call and the same list is returned on every later call; each task runs
     * until it has succeeded once.
     * </p>
     */
    synchronized List<InitializerTask> getStageOneTasks() {
        if (stageOneTasks == null) {
            stageOneTasks = runUntilSucceeded(buildStageOneTasks());
        }
        return stageOneTasks;
    }

    synchronized List<InitializerTask> getStageTwoTasks() {
        if (stageTwoTasks == null) {
            stageTwoTasks = runUntilSucceeded(List.of(getInitializerTaskForPeriodicLoadingRuleBasedModelResult()));
        }
        return stageTwoTasks;
    }

    private static List<InitializerTask> runUntilSucceeded(List<InitializerTask> tasks) {
        return tasks.stream().<InitializerTask>map(RunUntilSucceeded::new).toList();
    }

    private List<InitializerTask> buildStageOneTasks() {
        InitializerTask experimentConfigurationPeriodicLoadingTask = getInitializerTaskForPeriodicLoadingExperimentConfiguration();
        InitializerTask modelConfigurationPeriodicLoadingTask = getInitializerTaskForPeriodicLoadingModelConfiguration();
        InitializerTask ModelFeatureExtractorRegistrationInitializerTask = getInitializerTaskForRegisteringModelFeatureExtractor();
        InitializerTask ModelFeatureTransformerRegistrationInitializerTask = getInitializerTaskForRegisteringModelFeatureTransformer();
        return List.of(
                experimentConfigurationPeriodicLoadingTask,
                modelConfigurationPeriodicLoadingTask,
                ModelFeatureExtractorRegistrationInitializerTask,
                ModelFeatureTransformerRegistrationInitializerTask
        );
    }

    private InitializerTaskOnPeriodicTask getInitializerTaskForPeriodicLoadingModelConfiguration() {
        LocalCacheDao<String, ModelConfiguration> modelConfigurationCacheDao = new LocalCacheDao<>(localCacheRegistry);
        Dao<String, String> fileIdentifierCacheDao = new LocalCacheDao<>(localCacheRegistry);
        DefaultLoader<ConfigurationLoaderInput> modelConfigurationLoader = new DefaultConfigurationLoader<>(
                fileIdentifierCacheDao, fileDao, modelConfigurationCacheDao, CACHE_KEY_MODEL_CONFIGURATION, ModelConfiguration.class,
                mapper
        );
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("model-configuration");
        return getInitializerTaskForPeriodicLoadingConfiguration(
                "ModelConfigurationPeriodicLoading",
                taskConfiguration.getPeriodMs(),
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs(),
                executor,
                modelConfigurationLoader,
                "model"
        );
    }

    private InitializerTaskOnPeriodicTask getInitializerTaskForPeriodicLoadingExperimentConfiguration() {
        LocalCacheDao<String, ExperimentConfiguration> experimentConfigurationCacheDao = new LocalCacheDao<>(localCacheRegistry);
        Dao<String, String> fileIdentifierCacheDao = new LocalCacheDao<>(localCacheRegistry);
        DefaultConfigurationLoader<ExperimentConfiguration> defaultConfigurationLoader = new DefaultConfigurationLoader<>(
                fileIdentifierCacheDao,
                fileDao,
                experimentConfigurationCacheDao,
                CACHE_KEY_EXPERIMENT_CONFIGURATION,
                ExperimentConfiguration.class,
                mapper
        );
        ExperimentConfigurationLoader experimentConfigurationLoader = new ExperimentConfigurationLoader(
                defaultConfigurationLoader,
                ExperimentManagerFactory.getInstance().provideExperimentConfigurationProvider(),
                ExperimentManagerFactory.getInstance().provideTreatmentAllocator()
        );
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("experiment-configuration");
        return getInitializerTaskForPeriodicLoadingConfiguration(
                "ExperimentConfigurationPeriodicLoading",
                taskConfiguration.getPeriodMs(),
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs(),
                executor,
                experimentConfigurationLoader,
                "experiment"
        );
    }

    ModelResultPeriodicLoadingInitializerTask getInitializerTaskForPeriodicLoadingRuleBasedModelResult() {
        LocalCacheDao<String, ModelConfiguration> modelConfigurationCacheDao = new LocalCacheDao<>(localCacheRegistry);
        ConfigurationProvider<ModelConfiguration> modelConfigurationProvider = new ModelConfigurationProvider(modelConfigurationCacheDao);
        Dao<String, Double> modelResultsCacheDao = new LocalCacheDao<>(localCacheRegistry);
        Dao<String, String> fileIdentifierCacheDao = new LocalCacheDao<>(localCacheRegistry);
        DefaultLoader<ModelResultLoaderInput> modelResultLoader = new RuleBasedModelResultLoader(
                fileIdentifierCacheDao, modelResultsCacheDao, fileDao
        );
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("model-result.rule-based");
        return getInitializerTaskForPeriodicLoadingModelResult(
                "RuleBasedModelResultPeriodicLoading",
                taskConfiguration.getPeriodMs(),
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs(),
                executor,
                modelConfigurationProvider,
                modelResultLoader
        );
    }


    private InitializerTaskOnPeriodicTask getInitializerTaskForPeriodicLoadingConfiguration(
            String taskName,
            long periodMs,
            int maximumAttempts,
            long minDelayBeforeAttemptMs,
            long maxDelayBeforeAttemptMs,
            ScheduledExecutorService executor,
            DefaultLoader<ConfigurationLoaderInput> configurationLoader,
            String configType
    ) {
        ConfigurationPeriodicLoadingTask periodicLoadingTask = new ConfigurationPeriodicLoadingTask(
                sspIdentifier,
                taskName,
                periodMs,
                executor,
                configurationLoader,
                configType,
                bucket
        );

        return new InitializerTaskOnPeriodicTask(
                taskName + "Initializer",
                maximumAttempts,
                minDelayBeforeAttemptMs,
                maxDelayBeforeAttemptMs,
                periodicLoadingTask
        );
    }

    private ModelResultPeriodicLoadingInitializerTask getInitializerTaskForPeriodicLoadingModelResult(
            String taskName,
            long periodMs,
            int maximumAttempts,
            long minDelayBeforeAttemptMs,
            long maxDelayBeforeAttemptMs,
            ScheduledExecutorService executor,
            ConfigurationProvider<ModelConfiguration> modelConfigurationProvider,
            DefaultLoader<ModelResultLoaderInput> modelResultLoader
    ) {
        ModelResultPeriodicLoadingTask task = new ModelResultPeriodicLoadingTask(
                sspIdentifier,
                taskName,
                periodMs,
                executor,
                modelConfigurationProvider,
                modelResultLoader,
                bucket
        );
        return new ModelResultPeriodicLoadingInitializerTask(
                taskName + "Initializer",
                maximumAttempts,
                minDelayBeforeAttemptMs,
                maxDelayBeforeAttemptMs,
                task
        );
    }

    private InitializerTask getInitializerTaskForRegisteringModelFeatureExtractor() {
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("model-feature.extractor");
        return getInitializerTaskForRegisteringModelFeatureOperator(
                "ModelFeatureExtractorRegistration",
                executor,
                ExtractorRegistryFactory.getInstance().getSingleton(),
                Extractor.class,
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs()
        );
    }

    private InitializerTask getInitializerTaskForRegisteringModelFeatureTransformer() {
        TaskConfiguration taskConfiguration = getTaskConfigurationFromProperties("model-feature.transformer");
        return getInitializerTaskForRegisteringModelFeatureOperator(
                "ModelFeatureTransformerRegistration",
                executor,
                TransformerRegistryFactory.getInstance().getSingleton(),
                Transformer.class,
                taskConfiguration.getMaximumAttempts(),
                taskConfiguration.getMinDelayBeforeAttemptMs(),
                taskConfiguration.getMaxDelayBeforeAttemptMs()
        );
    }

    private <T extends ModelFeatureOperator> InitializerTaskOnOneShotTask getInitializerTaskForRegisteringModelFeatureOperator(
            String taskName,
            ScheduledExecutorService executor,
            Registry<T> registry,
            Class<T> type,
            int maximumAttempts,
            long minDelayBeforeAttemptMs,
            long maxDelayBeforeAttemptMs
    ) {

        ModelFeatureOperatorRegistrySetupTask<T> task = new ModelFeatureOperatorRegistrySetupTask<>(
                taskName,
                executor,
                registry,
                type
        );
        return new InitializerTaskOnOneShotTask(
                taskName + "Initializer",
                maximumAttempts,
                minDelayBeforeAttemptMs,
                maxDelayBeforeAttemptMs,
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
