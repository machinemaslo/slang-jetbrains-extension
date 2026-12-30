; The direct edge to merge bypasses the definition of value.
define i32 @invalid(i1 %condition) {
  br i1 %condition, label %left, label %merge
left:
  %value = add i32 1, 2
  br label %merge
merge:
  ret i32 %value
}
