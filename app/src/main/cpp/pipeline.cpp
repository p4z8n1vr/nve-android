#include "pipeline.hpp"
#include <stdexcept>

namespace nve::pipeline {
namespace {
using enum Step;
int count(int value) {
    if (value<0 || value>250000) throw std::runtime_error("Invalid OIV operation count");
    return value;
}
struct Run {
    const Callback& callback;
    bool registrations;
    int remaining=250000;

    int call(Step op, int index=0) const {
        const int result=callback(op,index);
        if (result<0) throw std::runtime_error("Archive operation failed");
        return result;
    }
    void archive(int depth) {
        if (--remaining<0) throw std::runtime_error("Archive limit exceeded");
        const int adds=count(call(AddCount));
        for (int i=0;i<adds;++i) call(Add,i);
        const int children=count(call(ChildCount));
        if (depth>=16 && children) throw std::runtime_error("Nested archive depth limit");
        for (int i=0;i<children;++i) {
            call(OpenChild,i);
            archive(depth+1);
            call(Attach,i);
        }
        if (registrations) call(Register);
        call(Write);
        call(Verify);
        call(Close);
    }
};
}
void run(int roots,int dlcs,bool registerDlc,const Callback& callback) {
    if (!count(roots)) throw std::runtime_error("Missing root archives");
    count(dlcs);
    Run job{callback,registerDlc};
    job.call(Extract);
    for(int i=0;i<roots;++i) job.call(CheckInput,i);
    for(int i=0;i<dlcs;++i) job.call(CheckDlc,i);
    job.call(Begin);
    for(int i=0;i<roots;++i) {
        job.call(OpenRoot,i);
        job.archive(0);
    }
    for(int i=0;i<dlcs;++i) job.call(Export,i);
    job.call(Finish);
}
}
