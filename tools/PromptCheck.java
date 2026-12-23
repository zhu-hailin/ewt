import dev.ewt.terminal.agent.*;
import java.util.*;

class PromptCheck {
 public static void main(String[] args) {
  var file = new AgentFileRef("Example.java","src/Example.java","C:/private/Example.java","java",88,true,true);
  var caret = new AgentCaret(44,9,1301);
  var symbol = new AgentSymbol("method SECRET()","private.SECRET",31,46,SymbolKind.METHOD,100);
  var warning = new AgentWarning("Warning","中文 SECRET","SECRET",11,13,3,4);
  var s1 = new AgentSelection(1,10,20,3,4,3,8);
  var s2 = new AgentSelection(2,30,35,6,6,2,6);
  var many = new AgentContextSnapshot(file,caret,List.of(s1,s2),symbol,List.of(),List.of(warning));
  var single = new AgentContextSnapshot(file,caret,List.of(),symbol,List.of(warning),List.of(warning));
  var mask = new AgentContextMask(true,true,null,true);
  var b=AgentPromptBuilder.INSTANCE;
  assert AgentTask.values()[0]==AgentTask.REFERENCE;
  assert AgentTask.REFERENCE.getMenuTitle().equals("引用代码");
  for(var task:AgentTask.values()){
   for(var snapshot:List.of(single,many)){
    var p=b.build(task,snapshot,null,mask);
    assert p.chars().allMatch(c -> c<128) && !p.contains("SECRET") && !p.contains("private") && !p.contains("offset");
    assert p.contains("Selected action: ")==(task!=AgentTask.REFERENCE);
    assert p.contains("Diagnostic: ")==(task==AgentTask.FIX_WARNING);
    assert p.contains("Selection: ")==(snapshot==many);
    assert p.contains("Cursor: ")==(snapshot==single);
   }
  }
  var some=AgentContextChips.INSTANCE.maskFor(many,Set.of("file","selection:2","warnings"));
  var ref=b.build(AgentTask.REFERENCE,many,"不存在则返回错误",some);
  assert ref.equals("File: src/Example.java (unsaved)\nSelection: L6:C2-L6:C6\nNote: 不存在则返回错误"):ref;
  assert !b.build(AgentTask.FIX_WARNING,many,null,some).contains("Diagnostic:");
  assert !b.build(AgentTask.REFERENCE,many,null,new AgentContextMask(false,false,null,false)).contains("Example");
  System.out.println("7 x 2 task/context cases and chip filters passed");
  System.out.println(ref);
  System.out.println(b.build(AgentTask.REVIEW,single,null,mask));
 }
}
