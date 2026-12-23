/*
 * Copyright 2017 Rundeck, Inc. (http://rundeck.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.rundeck.plugins.aws;


import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


import com.dtolabs.rundeck.core.common.IFramework;
import com.dtolabs.rundeck.core.common.INodeSet;
import com.dtolabs.rundeck.core.resources.ResourceModelSource;
import com.dtolabs.rundeck.core.resources.ResourceModelSourceException;
import com.dtolabs.rundeck.core.resources.SourceType;
import com.dtolabs.rundeck.core.resources.WriteableModelSource;
import com.dtolabs.rundeck.core.resources.format.ResourceFormatParser;
import com.dtolabs.rundeck.core.resources.format.ResourceFormatParserException;
import com.dtolabs.rundeck.core.resources.format.UnsupportedFormatException;
import com.dtolabs.utils.Streams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProviderChain;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider;
import software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.credentials.SystemPropertyCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.SdkSystemSetting;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.utils.SdkAutoCloseable;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import software.amazon.awssdk.services.sts.auth.StsWebIdentityTokenFileCredentialsProvider;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.profiles.Profile;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.AwsProfileRegionProvider;
import software.amazon.awssdk.regions.providers.AwsRegionProviderChain;
import software.amazon.awssdk.regions.providers.SystemSettingsRegionProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * Resource model source backed by a file stored in an S3 bucket, using the AWS SDK for Java v2.
 */
public class S3Base implements ResourceModelSource, WriteableModelSource, Closeable {

    private static final Logger logger = LoggerFactory.getLogger(S3Base.class);

    static final String DEFAULT_REGION = "us-east-1";

    /**
     * Matches regional AWS S3 hosts such as {@code s3.us-east-2.amazonaws.com},
     * {@code s3-us-west-2.amazonaws.com}, {@code s3.dualstack.eu-west-1.amazonaws.com} or
     * {@code s3-fips.us-gov-west-1.amazonaws.com}.
     */
    private static final Pattern AWS_S3_HOST =
            Pattern.compile("^(?:.+\\.)?s3(?:-fips)?[.-](?:dualstack\\.)?([a-z]{2}(?:-[a-z]+)+-\\d+)\\.amazonaws\\.com(?:\\.cn)?$");

    /**
     * Matches the global (legacy us-east-1) AWS S3 endpoint, for which AWS SDK v1 discovered the
     * bucket region automatically.
     */
    private static final Pattern AWS_S3_GLOBAL_HOST =
            Pattern.compile("^(?:.+\\.)?s3(?:-external-1)?\\.amazonaws\\.com$");

    private String accessKey;
    private String secretKey;
    private boolean useKey = false;

    private boolean pathStyle = false;

    private String regionName;
    private String endpoint;
    private boolean useSigV2 = false;

    private String bucket;
    private String filePath;
    private String extension;


    private boolean writable=false;

    private IFramework framework;
    private S3Client s3Client;

    /**
     * Web identity credentials for this source. Held here so {@link #close()} can release the
     * STS client that this plugin owns.
     */
    private final WebIdentityCredentials webIdentityCredentials = new WebIdentityCredentials();

    /**
     * Shared-file credentials for this source. Assume-role profiles get an STS client pinned to
     * this plugin's HTTP client, and {@link #close()} releases it.
     */
    private final ProfileCredentials profileCredentials = new ProfileCredentials();


    /**
     * Sets the S3 client to use instead of building one from the configuration.
     *
     * @param s3Client client to use
     */
    public void setS3Client(S3Client s3Client){
        this.s3Client = s3Client;
    }

    public S3Base(String bucket, String filePath,
           String extension, IFramework framework){
        this.bucket=bucket;
        this.filePath=filePath;
        this.extension=extension;
        this.framework=framework;
    }

    /**
     * Uses static credentials instead of the default credentials provider chain.
     *
     * @param accessKey AWS access key id
     * @param secretKey AWS secret access key
     */
    public void setCredentials(String accessKey, String secretKey){
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.useKey = true;
    }

    /**
     * Sets the AWS region, also used to sign requests sent to a custom endpoint.
     *
     * @param region region name, e.g. us-east-1
     */
    public void setRegion(String region){
        this.regionName = region;
    }

    public void setWritable(){
        this.writable=true;
    }

    /**
     * Sets a custom S3 endpoint. When no scheme is given, https is assumed.
     *
     * @param endpoint endpoint host or URL
     */
    public void setEndpoint(String endpoint){
        this.endpoint = endpoint;
    }

    /**
     * Enables path-style access ({@code endpoint/bucket}) instead of virtual-hosted style
     * ({@code bucket.endpoint}), needed by most S3-compatible services.
     *
     * @param pathStyle true to use path-style access
     */
    public void setPathStyle(boolean pathStyle){
        this.pathStyle = pathStyle;
    }

    /**
     * Requests Signature Version 2. AWS SDK v2 does not support it, so a warning is logged
     * and Signature Version 4 is used.
     */
    public void setUseSigV2() {
        this.useSigV2=true;
    }

    @Override
    public INodeSet getNodes() throws ResourceModelSourceException {
        final ResourceFormatParser parser;
        try {
            parser = getResourceFormatParser();
        } catch (UnsupportedFormatException e) {
            throw new ResourceModelSourceException(
                    "Response content type is not supported: " + extension, e);
        }
        try (InputStream remoteFile = getFile()) {
            return parser.parseDocument(remoteFile);
        } catch (SdkException e) {//file doesn't exist
            throw new ResourceModelSourceException(
                    "Error requesting Resource Model Source from S3",e);
        } catch (ResourceFormatParserException e) {
            throw new ResourceModelSourceException(
                    "Error requesting Resource Model Source from S3, "
                            + "Content could not be parsed: "+e.getMessage(),e);
        } catch (IOException e) {
            throw new ResourceModelSourceException(
                    "Error reading Resource Model Source from S3: "+e.getMessage(),e);
        }

    }

    @Override
    public SourceType getSourceType() {
        return writable ? SourceType.READ_WRITE : SourceType.READ_ONLY;
    }

    @Override
    public WriteableModelSource getWriteable() {
        return writable ? this : null;
    }


    @Override
    public String getSyntaxMimeType() {
        try {
            return getResourceFormatParser().getPreferredMimeType();
        } catch (UnsupportedFormatException e) {
            e.printStackTrace();
        }
        return null;
    }

    @Override
    public String getSourceDescription() {
        return "S3 bucket: "+bucket+", file:"+filePath;
    }

    @Override
    public long readData(OutputStream sink) throws IOException, ResourceModelSourceException {
        if (!hasData()) {
            return 0;
        }
        try (InputStream inputStream = getFile()) {
            return Streams.copyStream(inputStream, sink);
        }
    }

    /**
     * Checks that the remote file exists with a HEAD request, without opening its content.
     *
     * @return true if the object can be read, false on any error (including not found)
     */
    @Override
    public boolean hasData() {
        try{
            getS3Client().headObject(HeadObjectRequest.builder().bucket(bucket).key(filePath).build());
        }catch (Exception e){
            return false;
        }
        return true;
    }

    @Override
    public long writeData(InputStream data) throws IOException, ResourceModelSourceException {
        if (!writable) {
            throw new IllegalArgumentException("Cannot write to file, it is not configured to be writeable");
        }
        File temp = isToFile(data);
        try {
            final INodeSet set = getResourceFormatParser().parseDocument(temp);
        } catch (ResourceFormatParserException e) {
            throw new ResourceModelSourceException(e);
        }
        putFile(temp);
        return temp.length();
    }

    /**
     * Builds the S3 client builder from the configured credentials, region, endpoint and
     * path-style setting.
     * <p>
     * The global endpoint ({@code s3.amazonaws.com}) is not used as an endpoint override;
     * instead cross-region access is enabled so the bucket's region is discovered, as AWS SDK
     * v1 did.
     * <p>
     * The HTTP client is the bundled Apache 5 client, the same one Rundeck Pro uses.
     * Leaving it to the SDK service loader loads {@code Apache5SdkHttpService} from the
     * process classpath with another classloader, which then fails with {@code not a subtype}.
     *
     * @return configured builder
     */
    S3ClientBuilder buildClientBuilder(){
        if (useSigV2) {
            logger.warn("Signature V2 is not supported in AWS SDK v2; using Signature V4.");
        }
        AwsCredentialsProvider credentialsProvider = useKey
                ? StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))
                : withAnonymousFallback(defaultCredentialsProvider(webIdentityCredentials, profileCredentials));
        S3ClientBuilder builder = S3Client.builder()
                .httpClientBuilder(Apache5HttpClient.builder())
                .credentialsProvider(credentialsProvider)
                .region(signingRegion())
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build());
        if (isGlobalAwsEndpoint()) {
            builder.crossRegionAccessEnabled(true);
        } else if (!isBlank(endpoint)) {
            builder.endpointOverride(normalizeEndpoint(endpoint));
        }
        return builder;
    }

    /**
     * Falls back to anonymous access when the given provider finds no credentials, matching the
     * AWS SDK v1 S3 client, so public objects can still be read without credentials. The last
     * successful provider is not cached, so credentials that appear later are picked up.
     *
     * @param provider primary credentials provider
     * @return provider chain ending with anonymous credentials
     */
    static AwsCredentialsProvider withAnonymousFallback(AwsCredentialsProvider provider){
        return AwsCredentialsProviderChain.builder()
                .reuseLastProviderEnabled(false)
                .credentialsProviders(provider, AnonymousCredentialsProvider.create())
                .build();
    }

    /**
     * Same order as {@code DefaultCredentialsProvider}, except web identity uses an STS client
     * pinned to this plugin's Apache 5 HTTP client. The SDK's own web identity provider builds a
     * separate STS client through the service loader, which fails in Rundeck Pro with
     * {@code Apache5SdkHttpService not a subtype}.
     *
     * @return credentials provider for sources that do not set a key and secret
     */
    static AwsCredentialsProvider defaultCredentialsProvider(WebIdentityCredentials webIdentity,
                                                             ProfileCredentials profile) {
        return AwsCredentialsProviderChain.builder()
                .reuseLastProviderEnabled(true)
                .credentialsProviders(
                        SystemPropertyCredentialsProvider.create(),
                        EnvironmentVariableCredentialsProvider.create(),
                        webIdentity,
                        profile,
                        ContainerCredentialsProvider.builder().build(),
                        InstanceProfileCredentialsProvider.create())
                .build();
    }

    /**
     * @return a web identity provider that can be closed with the source that owns it
     */
    static WebIdentityCredentials webIdentityCredentialsProvider() {
        return new WebIdentityCredentials();
    }

    /**
     * True when both the role ARN and the token file are set, either as environment variables
     * or as the JVM properties the SDK reads ({@code aws.roleArn}, {@code aws.webIdentityTokenFile}).
     *
     * @return whether web identity credentials are configured
     */
    static boolean webIdentityConfigured() {
        return settingPresent(SdkSystemSetting.AWS_ROLE_ARN)
                && settingPresent(SdkSystemSetting.AWS_WEB_IDENTITY_TOKEN_FILE);
    }

    private static boolean settingPresent(SdkSystemSetting setting) {
        return setting.getStringValue().filter(value -> !isBlank(value)).isPresent();
    }

    /**
     * STS region for web identity. Uses the SDK settings and profile chain, and stops before
     * the EC2 metadata lookup so a machine that is not EC2 does not wait on it.
     *
     * @return region for the web identity STS client
     */
    static Region webIdentityRegion() {
        try {
            Region region = new AwsRegionProviderChain(
                    new SystemSettingsRegionProvider(),
                    new AwsProfileRegionProvider()).getRegion();
            if (region != null) {
                return region;
            }
        } catch (SdkClientException ignored) {
            // No region in the environment, system properties, or profile.
        }
        return Region.of(DEFAULT_REGION);
    }

    /**
     * Releases the S3 client and, when web identity was used, the STS client this source owns.
     */
    @Override
    public void close() {
        if (s3Client != null) {
            s3Client.close();
            s3Client = null;
        }
        webIdentityCredentials.close();
        profileCredentials.close();
    }

    /**
     * Web identity (IRSA) credentials. Resolving throws when the role and token file are unset,
     * so the surrounding chain tries the next provider. The STS client is created only when
     * those settings are present, and {@link #close()} releases it.
     */
    static final class WebIdentityCredentials implements AwsCredentialsProvider, SdkAutoCloseable {
        private volatile StsWebIdentityTokenFileCredentialsProvider delegate;
        private volatile StsClient stsClient;

        @Override
        public AwsCredentials resolveCredentials() {
            if (!webIdentityConfigured()) {
                throw SdkClientException.create("Web identity token is not configured");
            }
            return delegate().resolveCredentials();
        }

        private StsWebIdentityTokenFileCredentialsProvider delegate() {
            StsWebIdentityTokenFileCredentialsProvider resolved = delegate;
            if (resolved == null) {
                synchronized (this) {
                    resolved = delegate;
                    if (resolved == null) {
                        StsClient client = webIdentityStsClient();
                        stsClient = client;
                        resolved = StsWebIdentityTokenFileCredentialsProvider.builder()
                                .stsClient(client)
                                .build();
                        delegate = resolved;
                    }
                }
            }
            return resolved;
        }

        @Override
        public void close() {
            StsWebIdentityTokenFileCredentialsProvider resolved = delegate;
            if (resolved != null) {
                resolved.close();
                delegate = null;
            }
            StsClient client = stsClient;
            if (client != null) {
                client.close();
                stsClient = null;
            }
        }
    }

    /**
     * Shared credentials file. A profile with {@code role_arn} assumes that role through an STS
     * client pinned to this plugin's Apache 5 HTTP client. The SDK profile provider builds its
     * own STS client, which fails in Rundeck Pro with {@code Apache5SdkHttpService not a subtype}.
     * A profile without {@code role_arn} is read by the SDK and does not open STS.
     */
    static final class ProfileCredentials implements AwsCredentialsProvider, SdkAutoCloseable {
        private final java.util.function.Supplier<ProfileFile> files;
        private final java.util.function.Supplier<String> names;
        private volatile AwsCredentialsProvider delegate;
        private final List<StsClient> stsClients = new ArrayList<>();

        ProfileCredentials() {
            this(ProfileFile::defaultProfileFile, S3Base::selectedProfileName);
        }

        ProfileCredentials(java.util.function.Supplier<ProfileFile> files,
                           java.util.function.Supplier<String> names) {
            this.files = files;
            this.names = names;
        }

        @Override
        public AwsCredentials resolveCredentials() {
            return delegate().resolveCredentials();
        }

        private AwsCredentialsProvider delegate() {
            AwsCredentialsProvider resolved = delegate;
            if (resolved == null) {
                synchronized (this) {
                    resolved = delegate;
                    if (resolved == null) {
                        resolved = providerFor(files.get(), names.get(), new HashSet<String>());
                        delegate = resolved;
                    }
                }
            }
            return resolved;
        }

        private AwsCredentialsProvider providerFor(ProfileFile file, String name, Set<String> seen) {
            if (!seen.add(name)) {
                throw SdkClientException.create("Circular source_profile: " + name);
            }
            Profile profile = file.profile(name)
                    .orElseThrow(() -> SdkClientException.create("Profile not found: " + name));
            if (!profile.property("role_arn").isPresent()) {
                return ProfileCredentialsProvider.builder().profileFile(file).profileName(name).build();
            }
            String sourceName = profile.property("source_profile")
                    .orElseThrow(() -> SdkClientException.create(
                            "source_profile must be set to assume a role from profile " + name));
            AwsCredentialsProvider source = providerFor(file, sourceName, seen);
            String roleArn = profile.property("role_arn").get();
            String sessionName = profile.property("role_session_name")
                    .orElse("aws-sdk-java-" + System.currentTimeMillis());
            AssumeRoleRequest.Builder request = AssumeRoleRequest.builder()
                    .roleArn(roleArn)
                    .roleSessionName(sessionName);
            profile.property("external_id").ifPresent(request::externalId);
            StsClient client = StsClient.builder()
                    .httpClientBuilder(Apache5HttpClient.builder())
                    .credentialsProvider(source)
                    .region(profile.property("region").filter(value -> !isBlank(value))
                            .map(Region::of)
                            .orElseGet(S3Base::webIdentityRegion))
                    .build();
            stsClients.add(client);
            return StsAssumeRoleCredentialsProvider.builder()
                    .stsClient(client)
                    .refreshRequest(request.build())
                    .build();
        }

        @Override
        public void close() {
            AwsCredentialsProvider resolved = delegate;
            if (resolved instanceof SdkAutoCloseable) {
                ((SdkAutoCloseable) resolved).close();
            }
            delegate = null;
            for (StsClient client : stsClients) {
                client.close();
            }
            stsClients.clear();
        }
    }

    /**
     * @return the profile selected by {@code AWS_PROFILE}, {@code aws.profile}, or {@code default}
     */
    static String selectedProfileName() {
        String env = System.getenv("AWS_PROFILE");
        if (!isBlank(env)) {
            return env.trim();
        }
        String property = System.getProperty("aws.profile");
        if (!isBlank(property)) {
            return property.trim();
        }
        return "default";
    }

    private static StsClient webIdentityStsClient() {
        return StsClient.builder()
                .httpClientBuilder(Apache5HttpClient.builder())
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .region(webIdentityRegion())
                .build();
    }

    private boolean isGlobalAwsEndpoint(){
        return !isBlank(endpoint) && AWS_S3_GLOBAL_HOST.matcher(endpointHost()).matches();
    }

    private String endpointHost(){
        String host = normalizeEndpoint(endpoint).getHost();
        return host == null ? "" : host.toLowerCase();
    }

    /**
     * Region used to sign requests. When the endpoint is a regional AWS S3 host, its region is
     * used, as AWS SDK v1 did; otherwise the configured region (or us-east-1 if none).
     *
     * @return signing region
     */
    Region signingRegion(){
        if (!isBlank(endpoint)) {
            Matcher matcher = AWS_S3_HOST.matcher(endpointHost());
            if (matcher.matches()) {
                return Region.of(matcher.group(1));
            }
        }
        return Region.of(isBlank(regionName) ? DEFAULT_REGION : regionName.trim());
    }

    private static URI normalizeEndpoint(String endpoint){
        String value = endpoint.trim();
        int schemeEnd = value.indexOf("://");
        if (schemeEnd > 0 && (value.regionMatches(true, 0, "https://", 0, "https://".length())
                || value.regionMatches(true, 0, "http://", 0, "http://".length()))) {
            value = value.substring(0, schemeEnd).toLowerCase() + value.substring(schemeEnd);
        } else {
            value = "https://" + value;
        }
        return URI.create(value);
    }

    /**
     * @param value value to check
     * @return true if the value is null, empty or whitespace only
     */
    static boolean isBlank(String value){
        return value == null || value.trim().isEmpty();
    }

    private S3Client getS3Client(){
        if(null == s3Client){
            s3Client = buildClientBuilder().build();
        }
        return s3Client;
    }

    private ResponseInputStream<GetObjectResponse> getFile() {
        logger.info("Reading Resource from S3. "+bucket+" "+filePath);
        ResponseInputStream<GetObjectResponse> object = getS3Client().getObject(
                GetObjectRequest.builder().bucket(bucket).key(filePath).build());
        String amazonContentType = object.response().contentType();
        //we can check the xml and json content type from amazon object data
        if(extension.equalsIgnoreCase("xml") || extension.equalsIgnoreCase("json")){
            if(amazonContentType != null && !amazonContentType.equalsIgnoreCase(getMimeType())){
                logger.warn("S3Object content type isn't equals to input content type.");
                logger.warn(
                        "S3 Object content type: "+amazonContentType + " expected content type:"+getMimeType());
            }
        }
        return object;
    }

    private void putFile(File file){
        logger.info("Writing Resource to S3. "+bucket+" "+filePath);
        getS3Client().putObject(
                PutObjectRequest.builder().bucket(bucket).key(filePath).contentType(getMimeType()).build(),
                RequestBody.fromFile(file));
    }


    private String getMimeType(){
        if(extension.equalsIgnoreCase("yaml")){
            return "text/yaml";
        }
        if(extension.equalsIgnoreCase("json")){
            return "application/json";
        }
        return "application/xml";
    }

    private ResourceFormatParser getResourceFormatParser() throws UnsupportedFormatException {
        return framework.getResourceFormatParserService().getParserForMIMEType(getMimeType());
    }

    private File isToFile(InputStream is) throws IOException, ResourceModelSourceException {
        try {
            final ResourceFormatParser parser = getResourceFormatParser();
            File temp = Files.createTempFile("temp", "." + parser.getPreferredFileExtension()).toFile();
            temp.deleteOnExit();
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                Streams.copyStream(is, fos);
            }
            return temp;
        } catch (UnsupportedFormatException e) {
            throw new ResourceModelSourceException(
                    "Response content type is not supported: " + extension, e);
        }
    }

}
