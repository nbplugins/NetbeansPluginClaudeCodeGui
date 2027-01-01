package io.github.nbplugins.claudecodegui.mcp;

import io.github.nbplugins.claudecodegui.mcp.BashFileWriteDetector.Result;
import io.github.nbplugins.claudecodegui.mcp.BashFileWriteDetector.Verdict;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for {@link BashFileWriteDetector}. */
class BashFileWriteDetectorTest {

    @TempDir
    Path tmp;

    private Path project;
    private Path outside;

    @BeforeEach
    void setUp() throws IOException {
        project = Files.createDirectory(tmp.resolve("project"));
        outside = Files.createDirectory(tmp.resolve("outside"));
    }

    private Result classify(String command, boolean strict) {
        String cmd = command.replace("$OUT", outside.toString()).replace("$PRJ", project.toString());
        return BashFileWriteDetector.classify(cmd, project.toString(), project.toString(), strict);
    }

    private Verdict verdict(String command) {
        return classify(command, false).verdict();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sed -i 's/a/b/' file.txt",
        "sed -ri.bak -e 's/a/b/' src/A.java",
        "sed --in-place 's/a/b/' a.txt b.txt",
        "perl -pi -e 's/a/b/' file.txt",
        "cat > notes.md <<'EOF'\nhello\nEOF",
        "echo hi >> $PRJ/log.txt",
        "printf 'x' | tee file.txt",
        "grep a b.txt &> out.txt",
        "cd src && sed -i 's/a/b/' A.java",
        "sudo sed -i 's/a/b/' file.txt",
        "ls; F=file.txt; sed -i s/a/b/ \"$F\"",
        "python3 - <<'EOF'\nS='src'\nopen(S+'/x.java','w').write('1')\nEOF",
        "python3 - <<'E'\np='tune-fedora.md'\ns=open(p,encoding='utf-8').read()\nopen(p,'w',encoding='utf-8').write(s)\nE",
        "python3 -c \"from pathlib import Path; Path('a.txt').write_text('x')\"",
        "python3 - <<E\nwith open('a.txt', mode='a') as f:\n    f.write('x')\nE",
        "node -e \"require('fs').writeFileSync('a.txt', 'x')\"",
        "python3 $OUT/new.py <<E\nE\ncat > $OUT/s.py <<'E'\nopen('a.txt','w')\nE\npython3 $OUT/s.py; sed -i s/a/b/ x",
        "cat > $OUT/w.py <<'E'\nopen('a.txt','w')\nE\npython3 $OUT/w.py",
    })
    void rejectsSingleFileEdits(String command) {
        assertEquals(Verdict.REJECT, verdict(command), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ls -la",
        "grep 'a>b' file.txt",
        "grep \"sed -i\" README.md",
        "git commit -m 'Fixed > handling'",
        "mvn test 2>&1 | tail -5",
        "mvn test > /dev/null 2>&1",
        "ls 2> errors.txt",
        "cat file > $OUT/copy.txt",
        "sed -i s/a/b/ $OUT/file.txt",
        "cd $OUT && echo x > y.txt",
        "S=$OUT; echo x > $S/y.txt",
        "sed -n '1,10p' file.txt",
        "[[ $a > b ]] && echo yes",
        "(( i > 2 )) && echo yes",
        "ssh root@host 'sed -i s/a/b/ /etc/x'",
        "ssh host bash <<'E'\necho a > /etc/x\nE",
        "python3 -m pytest -q",
        "python3 --version",
        "python3 build.py",
        "python3 -c 'import json,sys; print(json.load(open(\"a.json\")))'",
        "python3 - <<E\nimport re, sys\nsys.stdout.write(open('a.txt').read())\nE",
        "python3 - <<E\nopen('/tmp/out.json', 'w').write('{}')\nE",
        "curl -s u | python3 -m json.tool",
        "echo 'unterminated",
        "cd build && cmake .. > cmake.log 2>&1",
        "make > build/make.log; echo $? > build.status.log",
        "mvn package | tee target/build.txt",
        "S=$OUT; python3 - <<EOF\nopen('$S/x.txt','w').write('1')\nEOF",
        "python3 - <<'EOF'\nS='$OUT'\nopen(S+'/x.txt','w').write('1')\nEOF",
        "python3 - <<'EOF'\nS='$OUT'\nopen(f'{S}/x.txt','w').write('1')\nEOF",
        "# sed -i s/a/b/ file.txt\nls",
    })
    void passesHarmlessCommands(String command) {
        assertEquals(Verdict.PASS, verdict(command), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "python3 -c \"import subprocess; subprocess.run(['make'])\"",
        "python3 -c \"import os; os.system('ls')\"",
        "python3 - <<E\nimport shutil\nshutil.move('a','b')\nE",
        "python3 -c \"import os; os.rename('a','b')\"",
        "python3 -c \"import yaml; yaml.safe_load(open('a.yml'))\"",
        "python3 $OUT/missing.py",
        "cat code.py | python3",
        "node -e \"require('child_process').execSync('ls')\"",
    })
    void asksAboutUnrecognisedScripts(String command) {
        assertEquals(Verdict.ASK, verdict(command), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sed -i s/a/b/ src/*.java",
        "sed -i s/a/b/ src/**/*.java",
        "find . -name '*.java' -exec sed -i s/a/b/ {} +",
        "grep -rl a . | xargs sed -i s/a/b/",
        "for f in a b; do sed -i s/a/b/ \"$f\"; done",
        "python3 - <<E\nfrom pathlib import Path\nfor p in Path('.').rglob('*.java'):\n    p.write_text(p.read_text())\nE",
    })
    void bulkEditsPassUnlessStrict(String command) {
        assertEquals(Verdict.PASS, classify(command, false).verdict(), command);
        assertEquals(Verdict.REJECT, classify(command, true).verdict(), command);
    }

    @Test
    void readsScriptOutsideProject() throws IOException {
        Files.writeString(outside.resolve("w.py"), "open('a.txt', 'w').write('x')\n");
        Files.writeString(outside.resolve("r.py"), "print(open('a.txt').read())\n");
        Files.writeString(outside.resolve("w.sh"), "sed -i s/a/b/ a.txt\n");
        assertEquals(Verdict.REJECT, verdict("python3 $OUT/w.py"));
        assertEquals(Verdict.PASS, verdict("python3 $OUT/r.py"));
        assertEquals(Verdict.ASK, verdict("bash $OUT/w.sh"));
    }

    @Test
    void askCarriesTheScriptText() {
        Result result = classify("python3 - <<'E'\nimport subprocess\nsubprocess.run('x')\nE", false);
        assertEquals("import subprocess\nsubprocess.run('x')\n", result.script());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sed -i --expression='s/a/b/' file.txt",
        "sed -i --expression 's/a/b/' file.txt",
        "sed -i --file=fix.sed file.txt",
        "sed -i -es/a/b/ file.txt",
        "sed -ie 's/a/b/' file.txt",
        "sed -i 's/a/b/' 'src/app/[id]/page.tsx'",
        "sed -i 's/a/b/' src/app/\\[id\\]/page.tsx",
        "F='src/[id].ts'; sed -i s/a/b/ \"$F\"",
        "echo x > 'a?.txt'",
        "printf x | tee 'src/[id].ts'",
        "bash -c 'cd $OUT && pwd'; sed -i 's/a/b/' file.txt",
        "(cd $OUT && pwd); sed -i s/a/b/ file.txt",
        "x=$(cd $OUT && pwd); sed -i s/a/b/ file.txt",
        "echo $(sed -i s/a/b/ file.txt); cd $OUT",
        "case x in a) ls;; esac; sed -i s/a/b/ file.txt",
        "node -e \"const p = 'a.txt'; require('fs').writeFileSync(p, 'x')\"",
        "node -e \"require('fs').writeFileSync(target, 'x')\"",
        "node -e \"const w = require('fs').writeFileSync; w('a.txt', 'x')\"",
    })
    void stopsEditsThatNeedShellSemantics(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node -e \"require('fs').writeFileSync('$OUT/report.json', '{}')\"",
        "node -e \"const p = '$OUT/r'; require('fs').appendFileSync(p, 'x')\"",
        "node -e \"const {writeFileSync} = require('fs'); writeFileSync('$OUT/r', 'x')\"",
        "node -e \"require('fs').writeFileSync(1, 'x')\"",
        "bash -c 'cd $OUT; sed -i s/a/b/ file.txt'",
        "perl -MList::Util -e 'print 1' file.txt",
    })
    void passesWritesOutsideProject(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "sed -i s/a/b/ 'src/[id]'/*.tsx",
        "F='*.java'; sed -i s/a/b/ $F",
    })
    void unquotedMasksStayBulk(String command) {
        assertEquals(Verdict.PASS, classify(command, false).verdict(), command);
        assertEquals(Verdict.REJECT, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node --eval=\"require('fs').writeFileSync('file.txt','x')\"",
        "node --print=\"require('fs').writeFileSync('file.txt','x')\"",
        "node -r dotenv/config -e \"require('fs').writeFileSync('file.txt','x')\"",
        "python3 -c\"open('file.txt','w').write('x')\"",
        "python3 -Bc \"open('file.txt','w').write('x')\"",
        "python3 -v -c \"open('file.txt','w').write('x')\"",
        "python3 -W ignore -Xutf8 -c \"open('file.txt','w').write('x')\"",
        "python3 -c \"p='$OUT/s.txt'; p='file.txt'; open(p,'w').write('x')\"",
        "python3 - <<'E'\np='$OUT/s.txt'\nif 1: p='file.txt'\nopen(p,'w').write('x')\nE",
        "python3 - <<'E'\np='$OUT/s.txt'\nfor p in ['file.txt']:\n    open(p,'w').write('x')\nE",
        "python3 - <<'E'\np='$OUT/s.txt'\np, q = 'file.txt', 1\nopen(p,'w').write('x')\nE",
        "node -e \"let p='$OUT/s'; p='file.txt'; require('fs').writeFileSync(p,'x')\"",
        "node -e \"let p='$OUT/s'; ['file.txt'].forEach(p => require('fs').writeFileSync(p,'x'))\"",
        "cd $OUT; cd -; sed -i 's/a/b/' file.txt",
        "cd $OUT; cd \"$OLDPWD\"; sed -i s/a/b/ file.txt",
        "pushd $OUT; popd; sed -i s/a/b/ file.txt",
        "cd -P $PRJ; sed -i s/a/b/ file.txt",
    })
    void stopsEditsHiddenByOptionsOrReassignment(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node --version",
        "python3 -V",
        "python3 -m http.server",
        "cd; sed -i s/a/b/ file.txt",
        "python3 -c\"print(open('a.txt').read())\"",
    })
    void passesCommandsThatDoNotEditTheProject(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "python3 -c \"import json; json.dump({}, open('file.txt', encoding='utf-8', mode='w'))\"",
        "python3 -c \"open(mode='w', file='file.txt').write('x')\"",
        "python3 -c \"m='w'; open('file.txt', m)\"",
        "python3 -c \"import io; io.open('file.txt', 'a')\"",
        "python3 -c \"from pathlib import Path; Path('file.txt').open(encoding='utf-8', mode='w')\"",
        "node -e \"require('fs').openSync('file.txt', 'w')\"",
        "node -e \"require('fs').open('file.txt', 'a+', () => {})\"",
        "node -e \"require('fs').promises.open('file.txt', 'r+')\"",
    })
    void rejectsWritableOpens(String command) {
        assertEquals(Verdict.REJECT, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "python3 -c \"open('file.txt', encoding='utf-8').read()\"",
        "python3 -c \"open('file.txt', 'r', newline='')\"",
        "python3 -c \"open('$OUT/x', encoding='utf-8', mode='w').write('x')\"",
        "node -e \"require('fs').openSync('file.txt')\"",
        "node -e \"require('fs').openSync('file.txt', 'r')\"",
        "node -e \"require('fs').openSync('$OUT/x', 'w')\"",
    })
    void passesReadingAndOutsideOpens(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "cd $OUT && python3 -c \"import os; os.chdir('$PRJ'); open('file.txt','w').write('x')\"",
        "cd $OUT && node -e \"process.chdir('$PRJ'); require('fs').writeFileSync('file.txt','x')\"",
        "python3 -c \"open('file.txt', some_mode())\"",
        "python3 -c \"open(*args)\"",
        "node -e \"require('fs').openSync('file.txt', flags)\"",
    })
    void asksWhenTheTargetOrModeIsUnknown(String command) {
        assertEquals(Verdict.ASK, verdict(command), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "python3 -c \"from pathlib import Path; mode='w'; Path('file.txt').open(mode)\"",
        "for f in a.txt b.txt; do printf x > \"$f\"; done",
        "for f in a.txt b.txt; do echo | tee \"$f\"; done",
        "while read f; do echo x >> \"$f\"; done < list",
        "env -u FOO python3 -c \"open('file.txt','w').write('x')\"",
        "env --unset FOO -i A=1 sed -i s/a/b/ file.txt",
        "sudo -u root sed -i s/a/b/ file.txt",
        "nice -n 5 sed -i s/a/b/ file.txt",
        "timeout -s KILL -k 5 10 sed -i s/a/b/ file.txt",
        "stdbuf -o L sed -i s/a/b/ file.txt",
        "cd $OUT && env -C $PRJ sed -i s/a/b/ file.txt",
        "env -S 'sed -i s/a/b/ file.txt'",
        "if false; then cd $OUT; fi; sed -i 's/a/b/' file.txt",
        "false && cd $OUT; sed -i s/a/b/ file.txt",
        "true || cd $OUT; sed -i s/a/b/ file.txt",
        "test -d x &&\n cd $OUT; echo x > file.txt",
        "case $x in a) cd $OUT;; esac; sed -i s/a/b/ file.txt",
        "for d in a; do cd $OUT; done; sed -i s/a/b/ file.txt",
    })
    void stopsEditsBehindWrappersBranchesAndLoops(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "command -v sed -i file.txt",
        "cd $OUT && sed -i s/a/b/ file.txt",
        "mkdir -p $OUT/w && cd $OUT/w; echo x > file.txt",
        "cd $OUT || exit 1; sed -i s/a/b/ file.txt",
        "false && cd /; cd $OUT; sed -i s/a/b/ file.txt",
        "env -u FOO ls",
        "python3 -c \"from zipfile import ZipFile; ZipFile('a.zip').open('name')\"",
    })
    void passesWhereTheDirectoryOrProgramIsClear(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "f=$OUT/report; bash -c 'f=file.txt; printf x > \"$f\"'",
        "bash -o pipefail -c \"sed -i 's/a/b/' file.txt\"",
        "bash -eo pipefail -c \"sed -i s/a/b/ file.txt\"",
        "bash -c -o pipefail \"sed -i s/a/b/ file.txt\"",
        "printf '%s\\n' file.txt | xargs --max-args 1 sed -i 's/a/b/'",
        "ls | xargs -0rn 1 sed -i s/a/b/",
        "echo \"`sed -i 's/a/b/' file.txt`\"",
        "echo $(( $(sed -i s/a/b/ file.txt) + 1 ))",
        "cat <<E\n$(sed -i s/a/b/ file.txt)\nE",
        "node -e \"const r = /'/; require('fs').writeFileSync('file.txt', 'x')\"",
        "python3 - <<'E'\n# it's a comment\nopen('file.txt','w').write('x')\nE",
        "python3 -c \"print(f'{open(1)}'); open('file.txt','w')\"",
    })
    void stopsEditsBehindQuotingAndOptions(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "echo $((3 > 2))",
        "echo \"$((1 << 4))\"",
        "n=$(( (a+1) * 2 )); echo $n",
        "node -e \"console.log('writeFileSync')\"",
        "node -e \"// fs.writeFileSync('file.txt')\\nconsole.log(1)\"",
        "python3 -c \"print(\\\"open('file.txt', 'w')\\\")\"",
        "python3 - <<'E'\n# open('file.txt','w') would overwrite\ns = '''\nimport subprocess\nPath('a').write_text('x')\n'''\nprint(s)\nE",
        "echo '`sed -i s/a/b/ file.txt`'",
    })
    void passesTextThatOnlyLooksLikeAWrite(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "F=file.txt; if false; then F=$OUT/report; fi; printf x > \"$F\"",
        "F=file.txt; false && F=$OUT/report; sed -i s/a/b/ \"$F\"",
        "F=$OUT/report; if true; then F=file.txt; fi; printf x > \"$F\"",
        "env -S 'sed -i' 's/a/b/' file.txt",
        "env -S '-u FOO sed -i' s/a/b/ file.txt",
        "bash -n -c 'true' > file.txt",
        "bash +n -c \"sed -i s/a/b/ file.txt\"",
    })
    void stopsEditsAfterConditionalAssignmentsAndSplitStrings(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "bash -n -c \"sed -i 's/a/b/' file.txt\"",
        "bash -o noexec -c \"sed -i s/a/b/ file.txt\"",
        "sh -n <<'E'\nsed -i s/a/b/ file.txt\nE",
    })
    void passesSyntaxChecksAndCertainAssignments(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "S=\"open('file.txt','w').write('x')\"; python3 <<< \"$S\"",
        "F=file.txt; F=$OUT/report true; printf x > \"$F\"",
        "F=$OUT/report; export F=file.txt; printf x > \"$F\"",
        "F=$OUT/report; declare -x F=file.txt; printf x > \"$F\"",
        "cd $OUT && true & wait; printf x > file.txt",
        "true; cd $OUT &\nprintf x > file.txt",
        "cd $OUT | true; printf x > file.txt",
        "true | cd $OUT; printf x > file.txt",
        "bash -s -- arg <<'E'\nprintf x > file.txt\nE",
        "/usr/bin/env python3 -c \"open('file.txt','w').write('x')\"",
        "/usr/bin/timeout 5 sed -i s/a/b/ file.txt",
        "node --check a.js > file.txt",
    })
    void stopsEditsAcrossEnvironmentsAndStdin(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node --check <<'E'\nrequire('fs').writeFileSync('file.txt','x')\nE",
        "node -c <<'E'\nrequire('fs').writeFileSync('file.txt','x')\nE",
        "if [[ a > b ]]; then :; fi",
        "! [[ a > b ]]",
        "cd $OUT 2>&1 && sed -i s/a/b/ file.txt",
        "python3 <<< 'print(\"$HOME\")'",
    })
    void passesChecksAndComparisons(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "bash -c \"sed -i 's/a/b/' file.txt\"",
        "echo $(sed -i s/a/b/ file.txt)",
        "python3 - <<'EOF'\nopen(name + '.java','w').write('1')\nEOF",
        "python3 -c \"open(os.path.join('a', 'b'), 'w').write('x')\"",
        "cd $OUT; true & wait; printf x > file.txt",
        "cd $OUT; cd /; cd -; sed -i s/a/b/ file.txt",
        "pushd $OUT; sed -i s/a/b/ file.txt; popd",
        "F=file.txt; F=$OUT/report; printf x > \"$F\"",
        "if true; then ls; fi; cd $OUT; sed -i s/a/b/ file.txt",
        "(cd $OUT && echo x > y.txt)",
    })
    void asksAboutWhatItDoesNotFollow(String command) {
        assertEquals(Verdict.ASK, verdict(command), command);
    }

    @Test
    void shellQuestionShowsTheWholeCommand() {
        String command = "if true; then ls; fi; cd /tmp; sed -i s/a/b/ file.txt";
        assertEquals(command, classify(command, false).script());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "f() { cd $OUT; }; printf x > file.txt",
        "F=$OUT/s; F=file.txt G=$F; printf x > \"$G\"",
        "f=$OUT/s; for f in file.txt; do printf x > \"$f\"; done",
        "f=$OUT/s; select f in file.txt; do echo > \"$f\"; break; done",
        "f=$OUT/s; mapfile f < list; echo x > \"$f\"",
        "f=$OUT/; f+=x; echo x > \"$f\"",
    })
    void stopsEditsThroughRebindingAndFunctions(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "time -p sed -i 's/a/b/' file.txt",
        "[[ -f README.md ]] > result.txt",
        "[[ -f a && -f b ]]>result.txt",
        "bash -c 'echo>file.txt'",
        "python3 -c \"def save(): open('file.txt','w')\"",
        "node -e \"function f() { require('fs').writeFileSync('file.txt','x') }\"",
    })
    void stopsTimedTestedAndDeferredWrites(String command) {
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[[ $x && $a > b ]] && echo yes",
        "while [[ a < b ]]; do break; done",
        "time ls",
        "bash -c ls",
    })
    void passesComparisonsAndPlainCommands(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "python3 - <<'E'\ndef fix(s):\n    return s\n\nopen('file.txt','w').write(fix('x'))\nE",
        "node -e \"function f(s) { return s } require('fs').writeFileSync('file.txt', f('x'))\"",
    })
    void rejectsTopLevelWritesBesideFunctions(String command) {
        assertEquals(Verdict.REJECT, verdict(command), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node --input-type module -e \"import fs from 'node:fs'; fs.writeFileSync('file.txt','x')\"",
        "bash -s < $OUT/fix.sh",
        "bash < $OUT/fix.sh",
        "cat $OUT/fix.sh | bash",
        "echo 'sed -i s/a/b/ file.txt' | sh -s -- arg",
        "bash < $OUT/missing.sh",
    })
    void stopsScriptsFromStandardInput(String command) throws IOException {
        Files.writeString(outside.resolve("fix.sh"), "sed -i 's/old/new/' file.txt\n");
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "yes | bash install.sh",
        "bash < scripts/setup.sh",
        "echo ls | grep bash",
        "node --input-type module -e \"console.log(1)\"",
    })
    void passesProjectScriptsAndHarmlessInput(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node --env-file ./.env -e \"require('fs').writeFileSync('file.txt','x')\"",
        "bash -o errexit < $OUT/fix.sh",
        "cat $OUT/fix.sh | bash -eo errexit",
        "bash -O extglob < $OUT/fix.sh",
        "bash +o history -c \"echo>file.txt\"",
    })
    void stopsEditsBehindOptionValues(String command) throws IOException {
        Files.writeString(outside.resolve("fix.sh"), "printf x > file.txt\n");
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @Test
    void handlesEqualsEvalAndPerlSyntaxCheck() {
        assertEquals(Verdict.REJECT, verdict(
                "node --input-type module --eval=\"import fs from 'node:fs'; fs.writeFileSync('file.txt','x')\""));
        assertEquals(Verdict.PASS, verdict("perl -c -pi -e 's/a/b/' file.txt"));
        assertEquals(Verdict.ASK, verdict("perl -c -pi -e 'BEGIN { unlink q(x) }' file.txt"));
        assertEquals(Verdict.REJECT, verdict("perl -pi -e 's/c/d/' file.txt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node -e \"const fs=require('fs'); fs.writeFileSync('file.txt', fs.readFileSync('file.txt','utf8').split('\\n').filter(s => /['\\\"]/.test(s)).join('\\n'))\"",
        "env -S 'python3 -u' -c \"open('file.txt','w').write('x')\"",
        "printf '%s\\n' 'sed -i s/old/new/ file.txt' > $OUT/fix.sh && bash $OUT/fix.sh",
        "echo 'sed -i s/a/b/ file.txt' > $OUT/old.sh; bash $OUT/old.sh",
        "bash \"$UNKNOWN/fix.sh\"",
    })
    void stopsGeneratedAndMaskedEdits(String command) throws IOException {
        Files.writeString(outside.resolve("old.sh"), "ls\n");
        assertNotEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "bash scripts/build.sh $OUT/out",
        "bash -x install.sh",
    })
    void passesProjectScriptsWithArguments(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "node -p \"require('./package.json').version\"",
        "TMP=$(mktemp); curl -s http://x > \"$TMP\"",
        "D=$(mktemp -d); cd \"$D\"; echo a > a.txt",
        "python3 -c \"import sys; sys.stdout.buffer.write(open('a.txt','rb').read())\"",
        "python3 -c \"import sqlite3, socket, tempfile, urllib.request\"",
        "git apply --check <<'E'\nx\nE",
        "git apply fix.patch",
        "cd $OUT && patch -p1 <<'E'\nx\nE",
        "cp $OUT/image.png docs/image.png",
        "awk '{print $1}' file.txt",
        "ruby -e 'puts 1' file.txt",
        "ruby -rfileutils -e 'puts 1'",
    })
    void passesReadOnlyAndScratchCommands(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "patch -p1 <<'E'\n--- a/x\n+++ b/x\nE",
        "patch -p1 < fix.patch",
        "git apply <<'E'\nx\nE",
        "cat fix.patch | git -c core.autocrlf=false apply",
        "sed 's/a/b/' src/A.java > /tmp/A && mv /tmp/A src/A.java",
        "cat > $OUT/A.java <<'E'\nx\nE\ncp $OUT/A.java src/A.java",
        "T=$(mktemp); sed s/a/b/ a.txt > \"$T\"; mv \"$T\" a.txt",
        "python3 -c \"import urllib.request; urllib.request.urlretrieve('u', 'a.txt')\"",
    })
    void asksAboutEditsThroughPatchesAndCopies(String command) {
        assertEquals(Verdict.ASK, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "cat > $OUT/p.patch <<'E'\nx\nE\ngit apply $OUT/p.patch",
        "git apply --check $OUT/p.patch && git apply $OUT/p.patch",
        "patch -p1 -i $OUT/p.patch",
        "patch -p1 --input=$OUT/p.patch",
        "patch src/A.java $OUT/p.patch",
        "printf x > build/fix.patch; git apply --whitespace=nowarn build/fix.patch",
    })
    void asksAboutPatchFilesFromOutsideTheProject(String command) {
        assertEquals(Verdict.ASK, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "git apply --stat $OUT/p.patch",
        "patch --dry-run -p1 -i $OUT/p.patch",
        "patch -p1 -i fixes/a.patch",
        "patch -p 1 src/A.java",
        "cd $OUT && git apply p.patch",
    })
    void passesProjectPatchFilesAndPatchReports(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "git commit -m \"$(cat <<'EOF'\nFixed requests\n\nClaude doesn't wait (the hook isn't answered), so \"a -> b\" is shown.\nEOF\n)\"",
        "git commit -m \"$(cat <<'EOF'\nFixed things\n\n1) Renamed \"foo -> bar\"\nEOF\n)\"",
        "gh pr create --body \"$(cat <<-'END'\n\t(it isn't called) when `sed -i s/a/b/ Foo.java` runs\n\tEND\n)\"",
        "gh pr create --body \"$(cat <<'EOF'\n1) \"x -> y\"\nEOF)\"",
        "perl scripts/convert.pl -i input.txt",
        "ruby tools/gen.rb -i schema.json -o $OUT/out",
    })
    void passesCommitMessagesAndScriptArguments(String command) {
        assertEquals(Verdict.PASS, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "echo \"$(cat <<E\n)\nE\n)\"; sed -i s/a/b/ file.txt",
        "echo $((1<<2))\nsed -i s/a/b/ file.txt",
        "perl -i scripts/convert.pl file.txt",
        "perl -pi -e 's/a/b/' a.txt b.txt",
    })
    void stillRejectsEditsNearThem(String command) {
        assertEquals(Verdict.REJECT, classify(command, true).verdict(), command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ruby -i -pe 'sub(/a/, \"b\")' src/a.rb",
        "ruby -pi -e 'sub(/a/, \"b\")' src/a.rb",
        "awk -i inplace '{print $1}' file.txt",
        "gawk -i inplace -v x=1 '{print x}' file.txt",
    })
    void rejectsInPlaceRubyAndAwk(String command) {
        assertEquals(Verdict.REJECT, classify(command, true).verdict(), command);
    }

    @Test
    @Timeout(20)
    void analysesLargeScriptsQuickly() {
        String text = "x = 1\n".repeat(20_000);
        assertEquals(Verdict.REJECT,
                verdict("python3 - <<'E'\nopen('A.java','w').write('''" + text + "''')\nE"));
    }

    @Test
    void survivesVeryLongAndVeryLargeScripts() {
        String body = "def f():\n" + "    x = 1\n".repeat(5_000);
        assertEquals(Verdict.REJECT, verdict("python3 - <<'E'\n" + body + "open('a.txt','w')\nE"));
        String huge = "x = 1\n".repeat(50_000);
        assertEquals(Verdict.ASK, verdict("python3 - <<'E'\n" + huge + "E"));
    }

    @Test
    void handlesStdinNodeOptionsRegexAfterReturnAndComplexFStrings() {
        assertEquals(Verdict.REJECT, verdict("node --input-type module <<'E'\n"
                + "import fs from 'node:fs'; fs.writeFileSync('file.txt','x')\nE"));
        assertEquals(Verdict.REJECT, verdict("node - <<'E'\nfunction keep(s) { return /['\"]/.test(s); }\n"
                + "require('fs').writeFileSync('file.txt', 'x')\nE"));
        assertEquals(Verdict.ASK, verdict("python3 - <<'E'\nimport tempfile\n"
                + "open(f'{tempfile.gettempdir()}/report.txt','w').write('x')\nE"));
    }
}
