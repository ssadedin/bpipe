package bpipe.processors

import bpipe.Command
import bpipe.Runner
import bpipe.executor.JobEnvironment
import bpipe.layers.CommandLayer
import bpipe.layers.ShellHook

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Tests the container wrappers as layer boundaries. Rendered commands are run with a
 * fake <code>docker</code> on the PATH that skips docker's options and runs the container
 * command (everything after the image) locally, so the shell plumbing is tested without
 * a docker daemon.
 */
class ContainerWrapperTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder()

    File fakeBin

    @Before
    void setUp() {
        fakeBin = tmp.newFolder('bin')
        File docker = new File(fakeBin, 'docker')
        docker.text = '''#!/bin/sh
            while [ "$#" -gt 0 ] && [ "$1" != "fakeimage" ]; do shift; done
            shift
            exec "$@"
        '''.stripIndent()
        docker.setExecutable(true)
    }

    Command containerCommand(Map container, String text) {
        Command command = new Command(id: '7', command: text)
        command.setRawProcessedConfig([container: container])
        return command
    }

    /**
     * Apply the docker wrapper the way ThrottledDelegatingCommandExecutor does and return
     * the rendered command
     */
    String docker(Map container, String text, Closure configureLayers = null) {
        Command command = containerCommand([type: 'docker', image: 'fakeimage', shell: '/bin/sh'] + container, text)
        new DockerContainerWrapper(null).transform(command, [])
        assert command.shell == null
        if(configureLayers)
            configureLayers(command)
        return command.layers.render(command.command)
    }

    Map run(String script, List<String> shell) {
        ProcessBuilder pb = new ProcessBuilder(shell).redirectErrorStream(true)
        pb.environment().PATH = fakeBin.absolutePath + ':' + System.getenv('PATH')
        Process p = pb.start()
        p.outputStream.withWriter { it << script }
        String output = p.inputStream.text
        return [exit: p.waitFor(), output: output, lines: output.readLines()]
    }

    @Test
    void 'docker launch command has the configured options'() {
        String rendered = docker([options: ['--rm', '--network host'], inherit_user: false], 'echo hi')
        String launch = rendered.readLines().find { it.startsWith('docker run') }

        assert launch.startsWith('docker run -i --init --rm --network host --entrypoint /usr/bin/env')
        assert launch.contains("-w $Runner.runDirectory")
        assert launch.contains("-v $Runner.runDirectory:$Runner.runDirectory")
        assert launch.endsWith('fakeimage /bin/sh $__bpipe_errexit <<\'BPIPE_CONTAINER_EOF\'')
        assert !launch.contains('bpipe-aws')

        assert rendered.readLines()[-1] == 'BPIPE_CONTAINER_EOF'
    }

    @Test
    void 'docker init can be disabled and is not duplicated'() {
        assert !docker([init: false], 'echo hi').contains('--init')

        String launch = docker([options: ['--init', '--rm']], 'echo hi').readLines().find { it.startsWith('docker run') }
        assert launch.count('--init') == 1
    }

    @Test
    void 'docker default entrypoint omits the entrypoint option'() {
        assert !docker([entryPoint: 'default'], 'echo hi').contains('--entrypoint')
        assert docker([entryPoint: '/bin/tini'], 'echo hi').contains('--entrypoint /bin/tini')
    }

    @Test
    void 'mounts requested by other processors are added to the container'() {
        String rendered = docker([:], 'echo hi') { Command c -> c.layers.addMount('/scratch/bpipe-x-1-7') }
        assert rendered.contains('-v /scratch/bpipe-x-1-7:/scratch/bpipe-x-1-7')

        String quoted = docker([:], 'echo hi') { Command c -> c.layers.addMount('/scratch/with space') }
        assert quoted.contains("-v '/scratch/with space:/scratch/with space'")
    }

    @Test
    void 'container shell inherits errexit from the job shell'() {
        String rendered = docker([:], 'false\necho "after $((1+1))"')

        Map withErrexit = run(rendered, ['bash', '-e'])
        assert withErrexit.exit == 1 : withErrexit.output
        assert !withErrexit.lines.contains('after 2')

        Map withoutErrexit = run(rendered, ['bash'])
        assert withoutErrexit.exit == 0 : withoutErrexit.output
        assert withoutErrexit.lines.contains('after 2')
    }

    @Test
    void 'command text reaches the container unexpanded and the exit status is kept'() {
        String rendered = docker([:], 'X=inner\necho "X is $X"\nexit 3')
        Map r = run(rendered, ['bash', '-e'])
        assert r.exit == 3 : r.output
        assert r.lines == ['X is inner']
    }

    /**
     * Render a container command with the given environment, with the loader that executors put
     * in front of it
     */
    String dockerWithEnv(Map<String,String> env, String text) {
        Command command = containerCommand([type: 'docker', image: 'fakeimage', shell: '/bin/sh'], text)
        command.env = env
        new DockerContainerWrapper(null).transform(command, [])
        return JobEnvironment.scriptWithLoader(tmp.newFolder(), command, command.layers.render(command.command))
    }

    @Test
    void 'configured environment is set in the container but not in the job shell'() {
        // PATH and HOME are for the container: they must not affect how docker runs
        Map<String,String> env = [
            QUOTED: "it's \"quoted\" \$HOME `x` \\n =", EMPTY: '', PATH: '/container/bin:/usr/bin:/bin', HOME: '/container/home'
        ]
        fakeDockerReports('HOME', 'QUOTED')
        String rendered = dockerWithEnv(env, 'printf "%s|%s|%s|%s\\n" "$QUOTED" "${EMPTY-unset}" "$PATH" "$HOME"\nexit 3')
        for(List<String> shell in [['bash'], ['bash', '-e'], ['bash', '-e', '-o', 'pipefail'], ['sh', '-e']]) {
            Map r = run(rendered, shell)
            assert r.exit == 3 : r.output
            assert r.lines[0] == "docker sees HOME=${System.getenv('HOME')} QUOTED="
            assert r.lines[1] == "$env.QUOTED||$env.PATH|$env.HOME"
            assert r.lines.size() == 2
        }
    }

    @Test
    void 'container exiting before reading its whole script is not an error'() {
        String rendered = dockerWithEnv([A: 'b'], 'exit 0\n' + ('echo not run\n' * 50000))
        Map r = run(rendered, ['bash', '-e', '-o', 'pipefail'])
        assert r.exit == 0
        assert !r.output.contains('not run')
    }

    /**
     * Make the fake docker print the value of variables in its own environment
     */
    void fakeDockerReports(String... names) {
        File docker = new File(fakeBin, 'docker')
        docker.text = docker.text.replaceFirst('\n', java.util.regex.Matcher.quoteReplacement(
            '\necho "docker sees ' + names.collect { it + '=$' + it }.join(' ') + '"\n'))
    }

    @Test
    void 'job hooks run outside the container and inner hooks inside'() {
        String rendered = docker([:], 'echo "command sees ${JOBVAR:-unset} ${INNERVAR:-unset}"') { Command c ->
            c.layers.add(CommandLayer.JOB, new ShellHook(name: 'job', pre: 'JOBVAR=job; echo job-pre', post: 'echo "job-post $__bpipe_rc"'))
            c.layers.add(CommandLayer.INNER, new ShellHook(name: 'inner', pre: 'INNERVAR=inner; echo inner-pre', post: 'echo inner-post'))
        }
        for(List<String> shell in [['bash'], ['bash', '-e'], ['sh', '-e']]) {
            Map r = run(rendered, shell)
            assert r.exit == 0 : "$shell: $r.output"
            assert r.lines == ['job-pre', 'inner-pre', 'command sees unset inner', 'inner-post', 'job-post 0'] : shell
        }
    }

    @Test
    void 'container exit status is recorded by an enclosing heredoc as the SSH and AWS executors do'() {
        File exitFile = new File(tmp.root, 'cmd.exit')
        String rendered = docker([:], 'echo running\nexit 5')
        String cmdScript = "bash <<'BPIPEEOF'\n" + rendered + "echo \$? > $exitFile.absolutePath\n\nBPIPEEOF\n"
        Map r = run(cmdScript, ['bash'])
        assert r.lines == ['running'] : r.output
        assert exitFile.text.trim() == '5'
    }

    @Test
    void 'singularity launch command binds mounts and runs the shell with errexit'() {
        Command command = containerCommand([type: 'singularity', image: '/images/tool.sif', execOptions: '--nv'], 'echo hi')
        new SingularityContainerWrapper().transform(command, [])
        command.layers.addMount('/scratch/stage')
        assert command.shell == null

        String launch = command.layers.render(command.command).readLines()[0]
        assert launch == "singularity exec --nv -B $Runner.runDirectory -B /scratch/stage --pwd $Runner.runDirectory /images/tool.sif /bin/bash -e <<'BPIPE_CONTAINER_EOF'"
    }
}
