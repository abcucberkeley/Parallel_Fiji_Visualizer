#ifndef PFV_STOP_FLAG_H
#define PFV_STOP_FLAG_H

#include <jni.h>
#include <cstdint>

#include "jni_marshal.h"

// The flag that ends a read from another thread, when its image has been
// closed (StopFlag.java): an int in a direct buffer that Java's thread has for
// the reads it makes. A read asks for it once, when it begins, and looks at it
// between its pieces. The reference to the buffer that asking gives lives until
// the JNI function returns, and with it the int. A second int says whether
// planes of the read may be left out, as Java has them already.
//
// Header-only and free of upstream headers, like jni_marshal.h.

namespace pfv {

class StopFlag {
	int32_t* flag; // 0; 1 once it is raised; for tests -n: raised at the nth look
	bool taker = false;

	bool countsDown() const {
		const int32_t before = __atomic_fetch_add(flag, 1, __ATOMIC_RELAXED);
		if (before == -1) __atomic_store_n(flag, 1, __ATOMIC_RELAXED);
		return before >= -1;
	}

public:
	// A read that cannot be stopped
	StopFlag() : flag(nullptr) {}

	// The calling thread's; one that cannot be stopped if it has none
	explicit StopFlag(JNIEnv* env) : flag(nullptr) {
		if (env->ExceptionCheck()) return;
		jclass cls = env->FindClass("edu/abc/berkeley/StopFlag");
		jmethodID ask = cls == nullptr ? nullptr : env->GetStaticMethodID(cls, "currentFlag", "()Ljava/nio/ByteBuffer;");
		jobject buffer = ask == nullptr ? nullptr : env->CallStaticObjectMethod(cls, ask);
		// (the heap may be full: the read then goes on to its end)
		if (env->ExceptionCheck()) env->ExceptionClear();
		else if (buffer != nullptr) flag = (int32_t*)env->GetDirectBufferAddress(buffer);
		taker = flag != nullptr && flag[1] != 0;
		if (cls != nullptr) env->DeleteLocalRef(cls);
	}

	// Whether a plane of Java's that is null is to be left out, not an error
	bool leavesOut() const { return taker; }

	// By any thread
	bool isRaised() const {
		if (flag == nullptr) return false;
		const int32_t v = __atomic_load_n(flag, __ATOMIC_RELAXED);
		return v != 0 && (v > 0 || countsDown());
	}

	// Whether the read is to end here, with a Java exception pending. By the
	// thread that reads, with no array pinned
	bool ends(JNIEnv* env) const {
		if (!isRaised()) return false;
		throwRuntime(env, "The read was stopped: its image has been closed");
		return true;
	}
};

} // namespace pfv

#endif
