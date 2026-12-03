/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.blob;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.blob.FilesystemArchiveBlobStore;
import ai.kompile.cli.common.blob.HttpArchiveBlobStore;
import ai.kompile.cli.common.blob.S3ArchiveBlobStore;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.sync.PeerTls;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves configured {@link BlobStoreConfig.StoreEntry} entries into live {@link ArchiveBlobStore}
 * instances using Kompile's {@link CredentialStore} ({@code ~/.kompile/auth.json}), owner-only
 * secret files, or environment variables.
 */
public final class BlobStoreRegistry {

    public static final String CREDENTIAL_PROVIDER = "blob-store";

    private final Path kompileHome;
    private final CredentialStore credentialStore;

    public BlobStoreRegistry(Path kompileHome) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.credentialStore = new CredentialStore(this.kompileHome.resolve(CredentialStore.AUTH_FILE));
    }

    public CredentialStore credentialStore() {
        return credentialStore;
    }

    public void saveS3Credentials(String storeName, String accessKey, String secretKey) throws IOException {
        if (accessKey != null && !accessKey.isBlank()) {
            credentialStore.putApiKey(CREDENTIAL_PROVIDER, accessKeyName(storeName), accessKey.trim(), false);
        }
        if (secretKey != null && !secretKey.isBlank()) {
            credentialStore.putApiKey(CREDENTIAL_PROVIDER, secretKeyName(storeName), secretKey.trim(), false);
        }
    }

    public void saveBearerToken(String storeName, String token) throws IOException {
        if (token != null && !token.isBlank()) {
            credentialStore.putApiKey(CREDENTIAL_PROVIDER, tokenName(storeName), token.trim(), false);
        }
    }

    public void deleteCredentials(String storeName) throws IOException {
        credentialStore.deleteCredential(CREDENTIAL_PROVIDER, accessKeyName(storeName));
        credentialStore.deleteCredential(CREDENTIAL_PROVIDER, secretKeyName(storeName));
        credentialStore.deleteCredential(CREDENTIAL_PROVIDER, tokenName(storeName));
    }

    public boolean hasStoredCredentials(String storeName) {
        try {
            return readKey(accessKeyName(storeName)) != null
                    || readKey(secretKeyName(storeName)) != null
                    || readKey(tokenName(storeName)) != null;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Opens a single configured store by name. */
    public ArchiveBlobStore open(String storeName, BlobStoreConfig.StoreEntry entry) throws IOException {
        if (entry == null) {
            throw new IllegalArgumentException("Unknown blob store: " + storeName);
        }
        String provider = entry.provider == null ? "" : entry.provider.trim().toLowerCase(Locale.ROOT);
        return switch (provider) {
            case BlobStoreConfig.PROVIDER_FILESYSTEM -> {
                if (entry.localPath == null || entry.localPath.isBlank()) {
                    throw new IllegalArgumentException("Store '" + storeName + "' requires localPath");
                }
                yield new FilesystemArchiveBlobStore(Path.of(entry.localPath), entry.readOnly);
            }
            case BlobStoreConfig.PROVIDER_S3 -> {
                String access = resolveS3AccessKey(storeName, entry);
                String secret = resolveS3SecretKey(storeName, entry);
                String session = entry.useEnvCredentials ? env("AWS_SESSION_TOKEN") : null;
                yield new S3ArchiveBlobStore(
                        entry.endpoint, entry.region, entry.bucket, entry.prefix,
                        entry.pathStyle, entry.readOnly, access, secret, session);
            }
            case BlobStoreConfig.PROVIDER_KOMPILE_HTTP -> {
                String token = resolveBearerToken(storeName, entry);
                SSLContext sslContext = null;
                if (entry.fingerprint != null && !entry.fingerprint.isBlank()) {
                    try {
                        sslContext = PeerTls.clientContext(entry.fingerprint.trim());
                    } catch (Exception e) {
                        throw new IOException("Invalid TLS certificate fingerprint for store '" + storeName
                                + "': " + e.getMessage(), e);
                    }
                }
                yield new HttpArchiveBlobStore(entry.endpoint, token, entry.readOnly, sslContext);
            }
            default -> throw new IllegalArgumentException("Unsupported blob store provider: " + entry.provider);
        };
    }

    /** Opens all enabled stores in config (or a single named store if {@code onlyStore} is given). */
    public Map<String, ArchiveBlobStore> openStores(BlobStoreConfig config, String onlyStore) throws IOException {
        Map<String, ArchiveBlobStore> opened = new LinkedHashMap<>();
        if (config == null || config.stores == null) {
            return opened;
        }
        if (onlyStore != null && !onlyStore.isBlank() && !"all".equalsIgnoreCase(onlyStore)) {
            BlobStoreConfig.StoreEntry entry = config.stores.get(onlyStore);
            if (entry == null) {
                throw new IllegalArgumentException("Unknown blob store: " + onlyStore);
            }
            opened.put(onlyStore, open(onlyStore, entry));
            return opened;
        }
        for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : config.stores.entrySet()) {
            if (e.getValue() != null && e.getValue().enabled) {
                opened.put(e.getKey(), open(e.getKey(), e.getValue()));
            }
        }
        return opened;
    }

    private String resolveS3AccessKey(String storeName, BlobStoreConfig.StoreEntry entry) throws IOException {
        String stored = readKey(accessKeyName(storeName));
        if (stored != null && !stored.isBlank()) {
            return stored;
        }
        if (entry.useEnvCredentials) {
            String fromEnv = firstNonBlank(env("KOMPILE_BLOB_ACCESS_KEY"), env("AWS_ACCESS_KEY_ID"));
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return "";
    }

    private String resolveS3SecretKey(String storeName, BlobStoreConfig.StoreEntry entry) throws IOException {
        String stored = readKey(secretKeyName(storeName));
        if (stored != null && !stored.isBlank()) {
            return stored;
        }
        if (entry.secretFile != null && !entry.secretFile.isBlank()) {
            return PeerTls.readSecret(Path.of(entry.secretFile));
        }
        if (entry.useEnvCredentials) {
            String fromEnv = firstNonBlank(env("KOMPILE_BLOB_SECRET_KEY"), env("AWS_SECRET_ACCESS_KEY"));
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return "";
    }

    private String resolveBearerToken(String storeName, BlobStoreConfig.StoreEntry entry) throws IOException {
        String stored = readKey(tokenName(storeName));
        if (stored != null && !stored.isBlank()) {
            return stored;
        }
        if (entry.secretFile != null && !entry.secretFile.isBlank()) {
            return PeerTls.readSecret(Path.of(entry.secretFile));
        }
        if (entry.useEnvCredentials) {
            String fromEnv = env("KOMPILE_BLOB_TOKEN");
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return "";
    }

    private String readKey(String credentialName) throws IOException {
        ManagedCredential cred = credentialStore.read(CREDENTIAL_PROVIDER, credentialName);
        return cred == null ? null : cred.getKey();
    }

    private static String accessKeyName(String storeName) {
        return storeName.toLowerCase(Locale.ROOT) + ".access";
    }

    private static String secretKeyName(String storeName) {
        return storeName.toLowerCase(Locale.ROOT) + ".secret";
    }

    private static String tokenName(String storeName) {
        return storeName.toLowerCase(Locale.ROOT) + ".token";
    }

    private static String env(String name) {
        String val = System.getenv(name);
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }
}
