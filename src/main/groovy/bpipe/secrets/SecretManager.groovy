/*
 * Copyright (c) 2026 MCRI, authors
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
 * HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
 * FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR
 * THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package bpipe.secrets

import java.util.concurrent.ConcurrentHashMap

import bpipe.Command
import bpipe.Config
import bpipe.PipelineError
import bpipe.Utils
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Holds the secrets defined in the <code>secrets</code> section of <code>bpipe.config</code>
 * and issues them for commands.
 * <p>
 * Configuration:
 * <pre>
 * secrets {
 *     my_token {
 *         type = "file"                 // which {@link SecretProvider} to use
 *         path = "~/.secrets/token.env" // provider specific settings
 *         lifetime_buffer = "1:00:00"   // for expiring secrets: lifetime beyond the walltime
 *         default_walltime = "2:00:00"  // for expiring secrets: used if a command has no walltime
 *     }
 * }
 * stages {
 *     upload { secrets = ["my_token"] }  // or in a commands { } block
 * }
 * </pre>
 * Providers are created lazily, the first time a command needs the secret, so a pipeline
 * that never runs a command needing a secret never contacts its provider.
 */
@Log
@CompileStatic
class SecretManager {

    /**
     * Built in secret types. A type containing a '.' is treated as the name of a class
     * implementing {@link SecretProvider}.
     */
    static final Map<String,String> TYPES = [
        file: 'bpipe.secrets.FileSecretProvider',
        aws: 'bpipe.secrets.AWSSecretProvider',
    ]

    /**
     * Walltime assumed for a command that has none configured, if the secret does not set
     * default_walltime
     */
    static final long DEFAULT_WALLTIME_MS = 60 * 60 * 1000L

    /**
     * Lifetime buffer used if the secret does not set lifetime_buffer
     */
    static final long DEFAULT_BUFFER_MS = 60 * 60 * 1000L

    private static SecretManager instance

    /**
     * Configured secrets: name to configuration block (as plain maps)
     */
    final Map<String,Map<String,Object>> definitions

    private final Map<String,ManagedSecret> secrets = new ConcurrentHashMap<String,ManagedSecret>()

    SecretManager(Map<String,Map<String,Object>> definitions) {
        this.definitions = definitions
    }

    /**
     * The manager for the running pipeline, created from configuration on first use
     */
    synchronized static SecretManager getInstance() {
        if(instance == null)
            instance = new SecretManager(definitionsFromConfig(Config.userConfig))
        return instance
    }

    /**
     * Replace the manager (for tests)
     */
    synchronized static void setInstance(SecretManager manager) {
        instance = manager
    }

    /**
     * Read secret definitions from the user's configuration, converting the
     * ConfigObjects to plain maps
     */
    static Map<String,Map<String,Object>> definitionsFromConfig(Map userConfig) {
        Map<String,Map<String,Object>> result = new LinkedHashMap<String,Map<String,Object>>()
        Object secretsCfg = userConfig?.get('secrets')
        if(secretsCfg == null)
            return result

        if(!(secretsCfg instanceof Map))
            throw new PipelineError("The secrets section of bpipe.config should contain named blocks, one for each secret, but it was a ${secretsCfg.class.simpleName}")

        ((Map)secretsCfg).each { Object name, Object value ->
            if(!(value instanceof Map))
                throw new PipelineError("Secret $name in bpipe.config should be a block of settings (eg: $name { type = \"file\" ... }) but it was a ${value?.class?.simpleName}")
            result[String.valueOf(name)] = toPlainMap((Map)value)
        }
        return result
    }

    private static Map<String,Object> toPlainMap(Map map) {
        Map<String,Object> result = new LinkedHashMap<String,Object>()
        map.each { Object k, Object v ->
            result[String.valueOf(k)] = v instanceof Map ? toPlainMap((Map)v) : v
        }
        return result
    }

    Set<String> getNames() {
        return definitions.keySet()
    }

    boolean isDefined(String name) {
        return definitions.containsKey(name)
    }

    /**
     * Resolve a <code>secrets</code> setting from a command's configuration into a list of
     * secret names, checking each one is defined.
     *
     * @param commandName   for messages
     * @param configValue   a single name or a list of names (or null / empty)
     * @return  the names, in order without duplicates; empty if none
     */
    List<String> resolveNames(String commandName, Object configValue) {
        if(configValue == null || configValue == false)
            return []

        List<String> names
        if(configValue instanceof CharSequence)
            names = [configValue.toString()]
        else
        if(configValue instanceof Collection)
            names = ((Collection)configValue).collect { String.valueOf(it) }
        else
            throw new PipelineError("The secrets setting for $commandName should be a list of secret names (eg: secrets = [\"my_secret\"]) but it was a ${configValue.class.simpleName}")

        for(String name in names) {
            if(!isDefined(name))
                throw new PipelineError(
                    "Command $commandName requires secret '$name', which is not defined in the secrets section of bpipe.config" +
                    (definitions ? " (defined secrets: ${definitions.keySet().join(', ')})" : " (no secrets are defined)"))
        }
        return names.unique()
    }

    /**
     * Check every <code>secrets</code> setting in the stages and commands sections of the
     * given configuration refers to defined secrets, so that a mistake is reported when
     * the pipeline starts rather than when the stage is reached.
     */
    void validateReferences(Map userConfig) {
        for(String section in ['stages', 'commands']) {
            Object sectionCfg = userConfig?.get(section)
            if(!(sectionCfg instanceof Map))
                continue
            ((Map)sectionCfg).each { Object name, Object cfg ->
                if(cfg instanceof Map && ((Map)cfg).containsKey('secrets'))
                    resolveNames("$section.$name".toString(), ((Map)cfg).get('secrets'))
            }
        }
        for(String name in definitions.keySet())
            get(name) // creates and configures the provider, so configuration errors show early too
    }

    /**
     * The managed secret with the given name, creating and configuring its provider
     * the first time
     */
    ManagedSecret get(String name) {
        ManagedSecret secret = secrets.get(name)
        if(secret != null)
            return secret
        synchronized(secrets) {
            secret = secrets.get(name)
            if(secret == null) {
                secret = create(name)
                secrets.put(name, secret)
            }
            return secret
        }
    }

    private ManagedSecret create(String name) {
        Map<String,Object> config = definitions.get(name)
        if(config == null)
            throw new PipelineError("Secret $name is not defined in the secrets section of bpipe.config")

        Object type = config.get('type')
        if(!type)
            throw new PipelineError("Secret $name in bpipe.config does not specify a type (available types: ${TYPES.keySet().join(', ')})")

        String className = type.toString().contains('.') ? type.toString() : TYPES.get(type.toString())
        if(className == null)
            throw new PipelineError("Secret $name in bpipe.config has unknown type '$type' (available types: ${TYPES.keySet().join(', ')})")

        SecretProvider provider
        try {
            provider = (SecretProvider)Class.forName(className).getDeclaredConstructor().newInstance()
        }
        catch(ClassNotFoundException e) {
            throw new PipelineError("Secret $name in bpipe.config has type '$type', but class $className could not be found")
        }
        provider.configure(name, config)

        long bufferMs = config.containsKey('lifetime_buffer') ? parseTime(name, 'lifetime_buffer', config.lifetime_buffer) : DEFAULT_BUFFER_MS
        log.info "Configured secret $name of type $type with provider ${provider.class.name} and lifetime buffer ${bufferMs}ms"
        return new ManagedSecret(name, provider, bufferMs)
    }

    /**
     * Issue each secret the command requires (see {@link Command#secrets}), reusing shared
     * leases where they cover the command's walltime.
     *
     * @return secret name to lease, in the order the command lists them
     */
    Map<String,SecretLease> issue(Command command) {
        Map<String,SecretLease> result = new LinkedHashMap<String,SecretLease>()
        for(String name in command.secrets) {
            SecretLease lease = get(name).acquire(requiredMs(name, command.processedConfig))
            log.info "Command ${command.id} (${command.name}) receives secret $name: $lease"
            result[name] = lease
        }
        return result
    }

    /**
     * How long a secret must remain valid for a command: its walltime, or if it has none,
     * the secret's default_walltime (or {@link #DEFAULT_WALLTIME_MS})
     */
    long requiredMs(String name, Map commandConfig) {
        Object walltime = commandConfig?.get('walltime')
        if(walltime)
            return parseTime(name, 'walltime', walltime)

        Map<String,Object> config = definitions.get(name)
        if(config?.containsKey('default_walltime'))
            return parseTime(name, 'default_walltime', config.default_walltime)

        return DEFAULT_WALLTIME_MS
    }

    private static long parseTime(String secretName, String setting, Object value) {
        try {
            return Utils.walltimeToMs(value)
        }
        catch(Exception e) {
            throw new PipelineError("Unable to parse $setting value '$value' used for secret $secretName: expected a number of seconds or a time in the form HH:MM:SS")
        }
    }
}
