#pragma once
#include <functional>

namespace nve::pipeline {
// Stable wire IDs shared with Patcher.Session. Each callback runs synchronously
// on the invoking worker. A negative result or exception stops the whole run.
enum class Step : int {
    Extract=1, CheckInput=2, CheckDlc=3, Begin=4, OpenRoot=5,
    AddCount=6, Add=7, ChildCount=8, OpenChild=9, Register=10,
    Write=11, Verify=12, Close=13, Attach=14, Export=15, Finish=16
};
using Callback = std::function<int(Step,int)>;
void run(int roots, int dlcs, bool registerDlc, const Callback& callback);
}
