// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package modelfeature

import (
	"fmt"
	"io"
	"os"
	"strings"
	"testing"

	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/stretchr/testify/mock"
	"github.com/stretchr/testify/suite"
	"golang.a2z.com/demanddriventrafficevaluator/interfaces"
	mockInterfaces "golang.a2z.com/demanddriventrafficevaluator/mocks/interfaces"
	"golang.a2z.com/demanddriventrafficevaluator/repository"
)

func TestConfigurationHandlerSuite(t *testing.T) {
	suite.Run(t, new(ConfigurationHandlerTestSuite))
}

var eTagString = "string"

type ConfigurationHandlerTestSuite struct {
	suite.Suite
	experimentConfigurationHandler *ConfigurationHandler[interfaces.ExperimentConfiguration]
	localCacheFactory              *mockInterfaces.LocalCacheFactoryInterface
	daoFactory                     *mockInterfaces.DaoFactoryInterface
	conditionalFetcher             *mockInterfaces.ConditionalS3ObjectFetcher
	dao                            interfaces.DaoFactoryInterface
	folderPrefix                   string
	s3FolderPrefix                 string
}

func (suite *ConfigurationHandlerTestSuite) SetupTest() {
	suite.localCacheFactory = mockInterfaces.NewLocalCacheFactoryInterface(suite.T())
	suite.daoFactory = mockInterfaces.NewDaoFactoryInterface(suite.T())
	suite.conditionalFetcher = mockInterfaces.NewConditionalS3ObjectFetcher(suite.T())
	suite.dao = conditionalDaoFactory{suite.daoFactory, suite.conditionalFetcher}

	dir, err := os.Getwd()
	suite.NoError(err, "Failed to get current working directory")
	suite.folderPrefix = dir + "/../testdata"

	suite.s3FolderPrefix = "s3://test-ssp"

	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.folderPrefix, "ssp", suite.daoFactory, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_Success() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent, err := os.ReadFile(suite.folderPrefix + "/ssp/configuration/experiment/config.json")
	suite.NoError(err, "Failed to read file")
	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, false, nil).
		Once()
	suite.daoFactory.EXPECT().
		ReadContent(mock.Anything).
		Return(fileContent, nil).
		Once()
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameConfiguration, repository.CacheKeyExperiment, mock.Anything, int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err, "Failed to load experiment configuration")
	suite.True(success, "Experiment configuration should be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_NotModifiedSkipsDownload() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		GetFromLocalCache(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier).
		Return(eTagString, true).
		Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, eTagString).
		Return(nil, true, nil).
		Once()

	// No ShouldRefresh, ReadContent or PutToLocalCache expectation: the mocks fail the test if any is called.
	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err)
	suite.False(success, "Unchanged experiment configuration should not be reloaded")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_FallsBackToGetS3ObjectWithoutConditionalFetcher() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.daoFactory, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		GetFromLocalCache(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier).
		Return(eTagString, true).
		Once()
	suite.daoFactory.EXPECT().
		GetS3Object(mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, nil).
		Once()
	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, eTagString).
		Return(false).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err)
	suite.False(success, "Unchanged experiment configuration should not be reloaded")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_ReturnError_FileNotFound() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(nil, false, fmt.Errorf("failed to get object from S3: error")).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error fetching s3 file: failed to get object from S3: error")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_NotLoadSinceShouldNotRefresh() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(false).
		Once()
	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, false, nil).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err, "Failed to load experiment configuration")
	suite.False(success, "Experiment configuration should not be loaded")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_ReturnError_ReadContentError() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, false, nil).
		Once()
	suite.daoFactory.EXPECT().
		ReadContent(mock.Anything).
		Return(nil, fmt.Errorf("ReadContent Error")).
		Once()

	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error getting data: ReadContent Error")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_ReturnError_InvalidJsonData() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent := []byte("invalid-json-data")
	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, false, nil).
		Once()
	suite.daoFactory.EXPECT().
		ReadContent(mock.Anything).
		Return(fileContent, nil).
		Once()

	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error unmarshaling JSON: invalid character 'i' looking for beginning of value")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_S3_ReturnError_PutToLocalCacheError() {
	suite.experimentConfigurationHandler = NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.dao, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", suite.localCacheFactory)

	suite.localCacheFactory.EXPECT().
		ShouldRefresh(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent, err := os.ReadFile(suite.folderPrefix + "/ssp/configuration/experiment/config.json")
	suite.NoError(err, "Failed to read file")
	suite.localCacheFactory.EXPECT().GetFromLocalCache(repository.CacheNameFileIdentifier, mock.Anything).Return(nil, false).Once()
	suite.conditionalFetcher.EXPECT().
		GetS3ObjectIfChanged(mock.Anything, mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, false, nil).
		Once()
	suite.daoFactory.EXPECT().
		ReadContent(mock.Anything).
		Return(fileContent, nil).
		Once()
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameConfiguration, repository.CacheKeyExperiment, mock.Anything, int64(0)).
		Return(false).
		Once()

	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error setting data to local cache [Configuration] with identifier [Experiment] and Value [{ExperimentConfiguration map[DemandDrivenTrafficEvaluatorSoftFilter:{DemandDrivenTrafficEvaluatorSoftFilter soft-filter [{T 80} {C 20}] 1654498800000 1727334000000 <nil>}] map[adsp_low-value_v2:DemandDrivenTrafficEvaluatorSoftFilter]}]")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_Success() {
	suite.localCacheFactory.EXPECT().
		ShouldRefreshLocal(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent, err := os.ReadFile(suite.folderPrefix + "/ssp/configuration/experiment/config.json")
	suite.NoError(err, "Failed to read file")
	suite.daoFactory.EXPECT().
		GetDataFromLocal(mock.Anything).
		Return(fileContent, nil).
		Once()
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameConfiguration, repository.CacheKeyExperiment, mock.Anything, int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err, "Failed to load experiment configuration")
	suite.True(success, "Experiment configuration should be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_ReturnError_FileNotFound() {
	suite.experimentConfigurationHandler.folderPrefix = "unknown-folder-prefix"

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error opening file: open unknown-folder-prefix/ssp/configuration/experiment/config.json: no such file or directory")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_NotLoadSinceShouldNotRefresh() {
	suite.localCacheFactory.EXPECT().
		ShouldRefreshLocal(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(false).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.NoError(err, "Failed to load experiment configuration")
	suite.False(success, "Experiment configuration should not be loaded")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_ReturnError_GetDataFromLocalError() {
	suite.localCacheFactory.EXPECT().
		ShouldRefreshLocal(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	suite.daoFactory.EXPECT().
		GetDataFromLocal(mock.Anything).
		Return(nil, fmt.Errorf("GetDataFromLocal Error")).
		Once()
	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error getting data: GetDataFromLocal Error")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_ReturnError_InvalidJsonData() {
	suite.localCacheFactory.EXPECT().
		ShouldRefreshLocal(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent := []byte("invalid-json-data")
	suite.daoFactory.EXPECT().
		GetDataFromLocal(mock.Anything).
		Return(fileContent, nil).
		Once()

	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error unmarshaling JSON: invalid character 'i' looking for beginning of value")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestLoad_ExperimentConfiguration_ReturnError_PutToLocalCacheError() {
	suite.localCacheFactory.EXPECT().
		ShouldRefreshLocal(repository.CacheKeyExperimentConfigurationFileIdentifier, mock.Anything).
		Return(true).
		Once()
	fileContent, err := os.ReadFile(suite.folderPrefix + "/ssp/configuration/experiment/config.json")
	suite.NoError(err, "Failed to read file")
	suite.daoFactory.EXPECT().
		GetDataFromLocal(mock.Anything).
		Return(fileContent, nil).
		Once()
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameConfiguration, repository.CacheKeyExperiment, mock.Anything, int64(0)).
		Return(false).
		Once()

	// The failed load resets the saved file identifier so the next Load retries.
	suite.localCacheFactory.EXPECT().
		PutToLocalCacheWithTTL(repository.CacheNameFileIdentifier, repository.CacheKeyExperimentConfigurationFileIdentifier, "", int64(0)).
		Return(true).
		Once()

	success, err := suite.experimentConfigurationHandler.Load()
	suite.EqualError(err, "error setting data to local cache [Configuration] with identifier [Experiment] and Value [{ExperimentConfiguration map[DemandDrivenTrafficEvaluatorSoftFilter:{DemandDrivenTrafficEvaluatorSoftFilter soft-filter [{T 80} {C 20}] 1654498800000 1727334000000 <nil>}] map[adsp_low-value_v2:DemandDrivenTrafficEvaluatorSoftFilter]}]")
	suite.False(success, "Experiment configuration should not be loaded successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestProvide_ExperimentConfiguration_Success() {
	config := interfaces.ExperimentConfiguration{}
	suite.localCacheFactory.EXPECT().
		GetFromLocalCache(repository.CacheNameConfiguration, repository.CacheKeyExperiment).
		Return(config, true).
		Once()

	actualConfig, err := suite.experimentConfigurationHandler.Provide()
	suite.NoError(err, "No error should occur")
	suite.Equal(config, *actualConfig, "Experiment configuration should be provided successfully")
}

func (suite *ConfigurationHandlerTestSuite) TestProvide_ExperimentConfiguration_ReturnError_GetFromLocalCacheError() {
	suite.localCacheFactory.EXPECT().
		GetFromLocalCache(repository.CacheNameConfiguration, repository.CacheKeyExperiment).
		Return(nil, false).
		Once()

	actualConfig, err := suite.experimentConfigurationHandler.Provide()
	suite.EqualError(err, "error getting Config from local cache [Configuration] with Key [Experiment]")
	suite.Nil(actualConfig, "Experiment configuration should be nil")
}

func (suite *ConfigurationHandlerTestSuite) TestProvide_ExperimentConfiguration_ReturnError_ConfigTypeCastError() {
	config := interfaces.ModelConfiguration{}
	suite.localCacheFactory.EXPECT().
		GetFromLocalCache(repository.CacheNameConfiguration, repository.CacheKeyExperiment).
		Return(config, true).
		Once()

	actualConfig, err := suite.experimentConfigurationHandler.Provide()
	suite.EqualError(err, "retrieved config is not of type [experiment]")
	suite.Nil(actualConfig, "Experiment configuration should be nil")
}

// Regression test for issue #29: a failed load must not leave the new ETag saved, or the
// next Load skips the file until it changes again.
func (suite *ConfigurationHandlerTestSuite) TestLoad_S3_RetriesAfterInvalidJson() {
	localCacheFactory := repository.NewLocalCacheFactory()
	handler := NewConfigurationHandler[interfaces.ExperimentConfiguration](suite.s3FolderPrefix, "ssp", suite.daoFactory, repository.CacheKeyExperimentConfigurationFileIdentifier, repository.CacheKeyExperiment, "experiment", localCacheFactory)

	fileContent, err := os.ReadFile(suite.folderPrefix + "/ssp/configuration/experiment/config.json")
	suite.Require().NoError(err)
	suite.daoFactory.EXPECT().
		GetS3Object(mock.Anything, mock.Anything, mock.Anything).
		Return(&s3.GetObjectOutput{ETag: &eTagString, Body: io.NopCloser(strings.NewReader(""))}, nil).
		Times(2) // same ETag both times
	suite.daoFactory.EXPECT().ReadContent(mock.Anything).Return([]byte("invalid-json-data"), nil).Once()
	suite.daoFactory.EXPECT().ReadContent(mock.Anything).Return(fileContent, nil).Once()

	success, err := handler.Load()
	suite.Error(err, "first load")
	suite.False(success, "first load")

	success, err = handler.Load()
	suite.NoError(err, "second load")
	suite.True(success, "second load must retry the unchanged file")
}
