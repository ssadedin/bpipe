package bpipe

import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CommandIdTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder()

    @Test
    void 'ids continue from the last one saved'() {
        File file = new File(tmp.root, 'commandid')
        CommandId first = new CommandId(file)
        List<String> ids = (1..12).collect { first.allocate() }
        assert ids == (0..11)*.toString()
        first.waitUntilSaved()
        assert file.text == '11'

        assert new CommandId(file).allocate() == '12'
    }

    @Test
    void 'the last id is saved when commands start at the same time'() {
        // Overlapping writes used to leave an older id in the file in several percent of cases
        ExecutorService threads = Executors.newFixedThreadPool(2)
        try {
            for(int i in 1..1000) {
                File file = new File(tmp.root, "commandid.$i")
                CommandId commandId = new CommandId(file)
                List<Future<String>> ids = (1..2).collect { threads.submit({ commandId.allocate() } as java.util.concurrent.Callable<String>) }
                assert ids*.get().toSet() == ['0', '1'] as Set
                commandId.waitUntilSaved()
                assert file.text == '1'
            }
        }
        finally {
            threads.shutdown()
        }
    }

    @Test
    void 'invalid or empty files are replaced'() {
        for(String text in ['', 'rubbish']) {
            File file = tmp.newFile()
            file.text = text
            assert new CommandId(file).allocate() == '0'
        }
    }

    @Test
    void 'ids are allocated even if they cannot be saved'() {
        CommandId commandId = new CommandId(new File(tmp.root, 'missing_dir/commandid'))
        assert commandId.allocate() == '0'
        assert commandId.allocate() == '1'
        commandId.waitUntilSaved()
    }
}
