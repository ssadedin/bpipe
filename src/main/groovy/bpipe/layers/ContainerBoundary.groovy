package bpipe.layers

import groovy.transform.CompileStatic

/**
 * The boundary between the {@link CommandLayer#JOB} and {@link CommandLayer#INNER} layers:
 * launches a container that runs the inner layer.
 * <p>
 * The inner layer is passed to the container's shell on stdin through a quoted heredoc,
 * so it reaches the container exactly as written (no expansion by the job shell). Paths
 * registered with {@link CommandLayers#addMount} are made available in the container at
 * the same path.
 */
@CompileStatic
abstract class ContainerBoundary {

    static final String DELIMITER = 'BPIPE_CONTAINER_EOF'

    /**
     * Shell variable holding <code>-e</code> when the job shell has errexit set, so the
     * container shell can be given the same setting
     */
    static final String ERREXIT_VAR = '__bpipe_errexit'

    /**
     * Shell that sets {@link #ERREXIT_VAR} from the job shell's options
     */
    static final String ERREXIT_DETECT = 'case $- in *e*) ' + ERREXIT_VAR + '=-e ;; *) ' + ERREXIT_VAR + '= ;; esac\n'

    /**
     * Characters that never need quoting in a shell word
     */
    private static final String SAFE_WORD = /^[A-Za-z0-9_@%+=:,.\/-]+$/

    /**
     * Shell variable in which the job shell holds variables to set in the container, one
     * <code>NAME=value</code> per line (see {@link bpipe.executor.JobEnvironment}). Unset if
     * there are none. Not exported, as the values may be secret.
     */
    static final String ENV_TEXT_VAR = '__bpipe_container_env'

    /**
     * Whether {@link #ENV_TEXT_VAR} may be set and has to be passed to the container
     */
    boolean passEnvironment = false

    /**
     * @return  a short name for the container runtime, for logging
     */
    abstract String getName()

    /**
     * @param mounts    host paths, in addition to those the boundary mounts itself, to make
     *                  available at the same path inside the container
     * @return  the shell that launches the container, with the container's shell
     *          reading its script from stdin. May span several lines; the heredoc is
     *          attached to the last one.
     */
    abstract String launchCommand(Collection<String> mounts)

    /**
     * @return  shell that runs the given inner layer inside the container
     */
    String render(String inner, Collection<String> mounts) {
        if(passEnvironment)
            return renderWithEnvironment(inner, mounts)

        StringBuilder b = new StringBuilder()
        b.append(launchCommand(mounts))
        b.append(" <<'").append(DELIMITER).append("'\n")
        b.append(inner)
        if(!inner.endsWith('\n'))
            b.append('\n')
        b.append(DELIMITER).append('\n')
        return b.toString()
    }

    /**
     * As {@link #render}, but the container's shell first reads the variables to set, which the
     * job shell adds in front of its script. They are read from a heredoc as literal text, so
     * need no quoting, and can't end the heredoc as every line contains '='.
     */
    private String renderWithEnvironment(String inner, Collection<String> mounts) {
        String launch = launchCommand(mounts)
        int lastLine = launch.lastIndexOf('\n') + 1

        // The group always succeeds: if the container's shell exits before reading all of its
        // script, that is not an error, even if the job shell uses pipefail
        return launch.substring(0, lastLine) + """\
{ {
if [ -n "\${$ENV_TEXT_VAR:-}" ]; then
cat <<'BPIPE_ENV_LOADER_EOF'
while IFS= read -r __bpipe_env_line; do
  case "\$__bpipe_env_line" in *=*) export "\$__bpipe_env_line" ;; esac
done <<'BPIPE_ENV_EOF'
BPIPE_ENV_LOADER_EOF
printf '%s' "\$$ENV_TEXT_VAR"
cat <<'BPIPE_ENV_LOADER_EOF'
BPIPE_ENV_EOF
unset __bpipe_env_line
BPIPE_ENV_LOADER_EOF
fi
cat <<'$DELIMITER'
""" + inner + (inner.endsWith('\n') ? '' : '\n') + DELIMITER + '\n} || :; } | ' + launch.substring(lastLine) + '\n'
    }

    /**
     * Quote a value as a single shell word, leaving simple values (paths, options)
     * unquoted so the command stays readable in logs
     */
    static String quote(Object value) {
        String text = String.valueOf(value)
        if(text ==~ SAFE_WORD)
            return text
        return "'" + text.replace("'", "'\"'\"'") + "'"
    }
}
