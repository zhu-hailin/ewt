import com.intellij.openapi.editor.impl.DocumentImpl;
import dev.ewt.terminal.agent.*;
import java.util.*;

class SyncCheck {
    public static void main(String[] args) {
        var d = new DocumentImpl("abc\nxyz\ntest\n", true);
        var file = new AgentFileRef("A.java","src/A.java","C:/src/A.java","java",4,true,true);
        var caret = new AgentCaret(2,2,5);
        var symbol = new AgentSymbol("method SECRET","A",2,3,SymbolKind.METHOD,4);
        var w = new AgentWarning("Error","SECRET",null,5,6,2,2);
        var a = DraftLocationsKt.selectionAt(d,1,4,7);
        var b = DraftLocationsKt.selectionAt(d,2,8,12);
        var snap = new AgentContextSnapshot(file,caret,List.of(a,b),null,List.of(w),List.of(w));
        var noSel = new AgentContextSnapshot(file,caret,List.of(),symbol,List.of(w),List.of(w));
        var locations = new DraftLocations(d,snap);
        var cursor = new DraftLocations(d,noSel);
        try {
            d.insertString(0,"first\nsecond\n");
            d.insertString(17,"  ");
            var keys = Set.of("file","selection:1","selection:2","warnings");
            var moved = locations.updated(keys);
            assert !moved.getCurrentFile().getUnsaved();
            assert moved.getSelections().get(0).getStartColumn()==3;
            assert moved.getSelections().get(0).getEndColumn()==5;
            assert moved.getSelections().get(1).getStartLine()==5;
            var p = AgentPromptBuilder.INSTANCE.build(AgentTask.FIX_WARNING,moved,null,AgentContextChips.INSTANCE.maskFor(moved,keys));
            assert p.contains("Selection: L4:C3-L4:C5") && p.contains("Diagnostic: L4:C4") && !p.contains("SECRET") && !p.contains("unsaved"):p;
            var m = cursor.updated(Set.of("file","symbol"));
            assert m.getCaret().getLine()==4 && m.getCaret().getColumn()==4;
            assert m.getSymbol().getStartLine()==4 && m.getSymbol().getEndLine()==5;
            d.deleteString(17,23);
            assert locations.updated(keys)==null;
            var kept = locations.updated(Set.of("file","selection:2"));
            assert kept.getSelections().size()==1 && kept.getSelections().get(0).getNumber()==2;
            assert kept.getSelections().get(0).getStartLine()==4;
            System.out.println("PASS caret, symbol, selection, warning, deletion, chip filtering, prompt");
        } finally {
            cursor.dispose();
            locations.dispose();
        }
    }
}
